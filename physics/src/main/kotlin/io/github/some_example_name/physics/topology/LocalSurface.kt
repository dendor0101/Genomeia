package io.github.some_example_name.physics

import kotlin.math.sqrt

/** Переиспользуемые строки смежности: разрыв меняет только концы ребра и его треугольники. */
class LocalSurface(
    private var body: BodyDefinition,
    private var topology: BakedTopology,
    private var boneOf: IntArray,
    private var dead: BooleanArray,
    /**
     * Радиус клетки — из состояния мира, а не из описания: у свободной частицы (субстанции)
     * его задаёт клиент при рождении (BodyState.activateFree). У клеток тел это то же число,
     * что в описании (radius = body.radius при загрузке и дописывании).
     */
    private var cellRadius: FloatArray,
    private val scale: Float,
    private val seal: Float,
    private val angleEps: Float,
    free: BooleanArray,
    probe: BooleanArray,
    private val probesEnabled: Boolean = true,
    /** Ёмкость массивов по клетке (не меньше числа клеток): уплотнение передаёт прежнюю, см. Capacity.kt. */
    capacity: Int = body.count,
) {
    var free = free; private set
    var probe = probe; private set
    var start = topology.vertStart; private set
    var adj = IntArray(topology.vertOther.size); private set
    var adjEnd = IntArray(maxOf(capacity, body.count)); private set
    var boundary = IntArray(adj.size); private set
    var opposite = IntArray(adj.size); private set
    var boundaryEnd = IntArray(adjEnd.size); private set
    var radius = FloatArray(adjEnd.size); private set
    var active = BooleanArray(adjEnd.size); private set

    /**
     * КЛЕТКИ, У КОТОРЫХ СМЕНИЛСЯ [active], с последней очистки — для клиента: игра берёт из
     * [active] свой флаг «клетка на краю» (сетка касаний сенсоров и поедания), чтобы край тела
     * был один на физику и игру (решение 03.11). Каждая клетка — не больше одного раза до
     * очистки (метка), поэтому журнал не длиннее числа клеток, даже если клиент его не читает.
     * Чистит клиент после чтения, а не шаг: рождение и гибель между шагами тоже меняют поверхность.
     * Новая поверхность (уплотнение, снимок) начинает журнал заново — клиент тогда сверяет всё.
     * Цена — сравнение в [update], то есть только на событиях топологии.
     */
    var activeChanged = IntArray(16); private set
    var activeChangedN = 0; private set
    private var activeChangedMark = BooleanArray(adjEnd.size)

    fun clearActiveChanged() {
        for (k in 0 until activeChangedN) activeChangedMark[activeChanged[k]] = false
        activeChangedN = 0
    }

    private fun noteActiveChanged(v: Int) {
        if (activeChangedMark[v]) return
        activeChangedMark[v] = true
        if (activeChangedN == activeChanged.size) activeChanged = activeChanged.copyOf(activeChangedN * 2)
        activeChanged[activeChangedN++] = v
    }

    /**
     * Мир дописал тело (BakedTopology.append): строки прежних клеток стоят там же, их
     * состояние копируется как есть; строки новых заполнит update. Массивы клеток
     * мира (boneOf, dead, free, probe) после роста — новые объекты, ссылки обновляются.
     */
    internal fun grow(body: BodyDefinition, boneOf: IntArray, dead: BooleanArray, cellRadius: FloatArray,
                      free: BooleanArray, probe: BooleanArray) {
        this.body = body; this.boneOf = boneOf; this.dead = dead; this.cellRadius = cellRadius
        this.free = free; this.probe = probe
        val n = body.count
        start = topology.vertStart
        // ЗАПАС ЁМКОСТИ (Capacity.kt, 29.11.2026): строки — по ёмкости топологии (она растёт изредка), массивы по клетке —
        // в полтора раза; места новых клеток — значения по умолчанию, как у копии прежде (строки заполнит update).
        adj = adj.atLeast(topology.vertOther.size)
        boundary = boundary.atLeast(adj.size); opposite = opposite.atLeast(adj.size)
        val cap = grownCapacity(adjEnd.size, n)
        adjEnd = adjEnd.atLeast(cap); boundaryEnd = boundaryEnd.atLeast(cap)
        radius = radius.atLeast(cap); active = active.atLeast(cap)
        activeChangedMark = activeChangedMark.atLeast(cap)
        java.util.Arrays.fill(adjEnd, cells, n, 0); java.util.Arrays.fill(boundaryEnd, cells, n, 0)
        java.util.Arrays.fill(radius, cells, n, 0.0f); java.util.Arrays.fill(active, cells, n, false)
        java.util.Arrays.fill(activeChangedMark, cells, n, false)
        cells = n
    }

    /** Клеток мира: массивы по клетке — с запасом ёмкости, их живая длина — эта. */
    private var cells = body.count

    /**
     * МИР УПЛОТНЁН: эта поверхность (над уплотнённой топологией) заполняется из [old] — строки
     * оставшихся клеток переезжают на свои новые начала, номера клеток в них переводятся
     * ([pNew]). Длина строки у оставшейся клетки та же: все её рёбра остались. Пересчёт
     * update по всем клеткам на 100k стоил ~24 мс; здесь — копирование.
     */
    internal fun compactFrom(old: LocalSurface, pNew: IntArray) {
        val os = old.start
        for (i in 0 until old.cells) {
            val j = pNew[i]
            if (j < 0) continue
            val from = os[i]; val to = start[j]
            for (s in from until old.adjEnd[i]) adj[to + s - from] = pNew[old.adj[s]]
            adjEnd[j] = to + old.adjEnd[i] - from
            for (s in from until old.boundaryEnd[i]) {
                boundary[to + s - from] = pNew[old.boundary[s]]
                val c = old.opposite[s]
                opposite[to + s - from] = if (c < 0) c else pNew[c]
            }
            boundaryEnd[j] = to + old.boundaryEnd[i] - from
            radius[j] = old.radius[i]; active[j] = old.active[i]
        }
    }

    /**
     * МИР УПЛОТНЁН — НА МЕСТЕ (перенос, шаг 3 «без пересборок мира», 30.11.2026): то же, что [compactFrom] в новую
     * поверхность, но в этих же массивах. Строка клетки уходит только вниз (новое начало строки не больше прежнего, строки
     * идут по возрастанию клеток), поэтому прямой проход ничего не затирает до чтения; ёмкость прежняя. Места строк за живой
     * частью не читаются (CompactCheck сверяет живые части). Журнал смен [active] начинается заново, как у новой.
     * [topology] — уплотнённая (её начала строк — новые массивы), массивы клеток мира — те же объекты (сдвиг на месте).
     */
    internal fun compactInPlace(topology: BakedTopology, body: BodyDefinition, boneOf: IntArray, dead: BooleanArray,
                                cellRadius: FloatArray, free: BooleanArray, probe: BooleanArray, pNew: IntArray, nOld: Int) {
        clearActiveChanged()
        val os = start; val ns = topology.vertStart
        val adj = adj; val adjEnd = adjEnd; val boundary = boundary; val opposite = opposite; val boundaryEnd = boundaryEnd
        lengthsBeforeLoop(os.size or ns.size or adj.size or adjEnd.size or boundary.size or opposite.size or
            boundaryEnd.size or radius.size or active.size or pNew.size)
        for (i in 0 until nOld) {
            val j = pNew[i]
            if (j < 0) continue
            val from = os[i]; val to = ns[j]
            val ae = adjEnd[i]; val be = boundaryEnd[i]
            for (s in from until ae) adj[to + s - from] = pNew[adj[s]]
            for (s in from until be) {
                boundary[to + s - from] = pNew[boundary[s]]
                val c = opposite[s]
                opposite[to + s - from] = if (c < 0) c else pNew[c]
            }
            adjEnd[j] = to + ae - from; boundaryEnd[j] = to + be - from
            radius[j] = radius[i]; active[j] = active[i]
        }
        val nNew = body.count
        java.util.Arrays.fill(adjEnd, nNew, nOld, 0); java.util.Arrays.fill(boundaryEnd, nNew, nOld, 0)
        java.util.Arrays.fill(radius, nNew, nOld, 0.0f); java.util.Arrays.fill(active, nNew, nOld, false)
        this.topology = topology; this.body = body; this.boneOf = boneOf; this.dead = dead; this.cellRadius = cellRadius
        this.free = free; this.probe = probe
        start = ns
        cells = nNew
    }

    fun update(v: Int) {
        var a = start[v]; var b = a; var degree = 0; var r = 0.0f
        for (s in start[v] until start[v + 1]) {
            val edge = topology.vertEdge[s]
            if (topology.edgeDead[edge]) continue
            val other = topology.vertOther[s]
            degree++
            if (boneOf[v] < 0 || boneOf[v] != boneOf[other]) adj[a++] = other
            if (topology.triUse[edge] > 1) continue
            boundary[b] = other; opposite[b++] = topology.opposite(edge)
            val dx = (body.x[v] - body.x[other]).toFloat()
            val dy = (body.y[v] - body.y[other]).toFloat()
            r = maxOf(r, 0.5f * sqrt(dx * dx + dy * dy) * seal)
        }
        adjEnd[v] = a; boundaryEnd[v] = b
        free[v] = degree == 0
        probe[v] = free[v] || topology.surfaceAngle(v) < 2.0f * Math.PI - angleEps
        val exposed = free[v] || (probesEnabled && probe[v])
        val was = active[v]
        active[v] = !dead[v] && (b > start[v] || exposed)
        if (active[v] != was) noteActiveChanged(v)
        if (r == 0.0f && (a == start[v] || exposed)) r = cellRadius[v] * scale
        radius[v] = if (dead[v]) 0.0f else r
    }
}
