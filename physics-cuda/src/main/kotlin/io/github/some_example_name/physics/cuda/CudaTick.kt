package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.JointsExport
import io.github.some_example_name.physics.SLOW_CONSTRAINT_PERIOD
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.TickInputExport
import io.github.some_example_name.physics.exportContactPairs
import io.github.some_example_name.physics.exportContactPrepare
import io.github.some_example_name.physics.exportContacts
import io.github.some_example_name.physics.exportPlastic
import io.github.some_example_name.physics.exportSleepWake
import io.github.some_example_name.physics.exportSubstep
import io.github.some_example_name.physics.momentumSnapshot

/**
 * ТИК ЦЕЛИКОМ НА КАРТЕ ОДНОЙ ЦЕПОЧКОЙ (этап 2, кусок 7, CUDA_PORT.md).
 *
 * Мир заливается один раз ([start]): частицы и стадии, широкая фаза и касания (они дальше живут на карте), пластичность.
 * Каждый тик ([tick]) карта получает с процессора только входы тика — мышцы, дорастание, липучки (их считает
 * PhysicsWorld.stepInputs) — и считает тик как solveTick: давление касаний тика с нуля, положения для среды, учёт импульса
 * с липучками; SUBSTEPS подшагов — плавность мышц и роста, обход блоков (липучки и общий предел), касания (широкая фаза на
 * чётном подшаге, CCD, пробой, сборка, учёт импульса, решение с упорами), ориентация контура, скорости с отскоком, на
 * последнем — вязкость, среда, снятие импульса; затем пластичность. Внутри тика хост ничего не читает: запуски — на место,
 * счётчики — на карте. После тика вызывающий смотрит флаги ([CudaSubstep.errors], [overflow]).
 *
 * Чего цепочка не делает — тогда тик за Kotlin, а мир заливается заново: события топологии (гибель, пробой, разрыв,
 * раздавливание — флаги карты; рождение), сон, тяга мышью, кость у рамки мира. Острова цепочке не нужны: биты те же.
 * Стадии конца тика, которые без событий меняют только свои счётчики (ловушки, складки, вывернутые треугольники, лопание от
 * давления — burstByPressure, removePersistentInversions), — у Kotlin: это решение «событие или нет», этап 3.
 */
class CudaTick(private val gpu: CudaSubstep, private val h: Float) {
    private var backwards = false

    /** Направление обхода связей после последнего подшага (у Kotlin — BodyState.sweepBackwards). */
    val sweepBackwards: Boolean get() = backwards
    private var contacts = false
    private var firstUpdate = true
    private var firstFull = false
    private var firstStatic = false
    private var alwaysFull = false

    /**
     * Залить мир [st] (между тиками: после тика Kotlin или в начале). Записанные графы тика остаются, но до первого запуска
     * после заливки каждый сверяется сухим прогоном (кусок 25, [tickGraph]). [keepBroadphase] — данные широкой фазы держит
     * карта (кусок 30, BodyState.deviceKeepsBroadphase): выгрузка их не несёт, слоты остаются; [restore] — сперва вернуть их
     * к снимку на начало тика (тик с событием посреди тика считается заново с начала).
     */
    fun start(st: BodyState, keepBroadphase: Boolean = false, restore: Boolean = false) {
        val keep = keepBroadphase && st.contactsOn && st.contacts != null
        // До заливки: та может выделить слоты снимка заново.
        if (keep && restore) gpu.broadphase.restoreSnapshot()
        ticksSinceStart = 0
        // Время — только для отчёта (exportNs, uploadNs), на логику не влияет.
        var t = System.nanoTime()
        val ex = st.exportSubstep(h, exportCache); val blocked = st.momentumSnapshot().blocked
        var t2 = System.nanoTime(); exportNs += t2 - t; exportParts[0] += t2 - t
        gpu.upload(ex, blocked)
        t = System.nanoTime(); uploadNs[0] += t - t2
        backwards = st.sweepBackwards
        contacts = st.contactsOn && st.contacts != null
        if (contacts) {
            val px = st.exportContactPairs(keep)
            t2 = System.nanoTime(); exportNs += t2 - t; exportParts[1] += t2 - t
            gpu.limitFixedTo(px.verts)
            gpu.broadphase.upload(px, resident = true)
            // Заливка могла выделить слоты снимка заново, а отброшенный тик (у Kotlin) берёт широкую фазу оттуда: начало тика
            // — снова в снимок (кусок 30).
            if (keep && restore) gpu.broadphase.snapshot()
            t = System.nanoTime(); uploadNs[1] += t - t2
            val cx = st.exportContacts(chain = true); val prepare = st.exportContactPrepare(chain = true)
            t2 = System.nanoTime(); exportNs += t2 - t; exportParts[2] += t2 - t
            gpu.contactUpload(cx, prepare, gpu.broadphase)
            gpu.chainStart()
            firstUpdate = true; firstFull = px.full; firstStatic = px.staticRebuild; alwaysFull = px.alwaysFull
            t = System.nanoTime(); uploadNs[2] += t - t2
        }
        val plastic = st.exportPlastic()
        val sleepWake = st.exportSleepWake()
        t2 = System.nanoTime(); exportNs += t2 - t; exportParts[3] += t2 - t
        gpu.plasticUpload(plastic)
        gpu.sleepUpload(sleepWake)
        uploadNs[3] += System.nanoTime() - t2
        for (g in graphs.values) g.checked = false
    }

    /**
     * Планы шагов прошлых выгрузок по наборам (кусок 28): следующая выгрузка пересобирает их только у наборов, чья версия
     * сменилась (событие задевает один-два набора из сотен).
     */
    val exportCache = io.github.some_example_name.physics.SubstepExportCache()

    /**
     * Цена заливок по частям (нс за все заливки, только для отчёта): выгрузка у Kotlin и копия на карту — мир (частицы и
     * стадии), широкая фаза, касания, пластичность и сон.
     */
    val exportParts = LongArray(4)
    val uploadNs = LongArray(4)

    /** Сколько раз граф тика после заливки прошёл сверку сухим прогоном и пошёл в дело без записи (для отчёта о цене). */
    var graphsKept = 0L; private set

    /** Время выгрузок мира у Kotlin во всех заливках (нс, для отчёта о цене заливки: остальное — копирование на карту). */
    var exportNs = 0L; private set

    /**
     * Тик на карте: [input] и [joints] — входы тика с процессора (после stepInputs), [fastAllowed] — быстрый проход
     * скоростей допущен (velocityFastAllowed: без мыши, хватки и гравитации — на весь тик).
     */
    fun tick(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean) {
        beginTick(input, joints)
        body(fastAllowed)
        ticksSinceStart++
    }

    /** Тик без входов: всё, что после заливки входов тика (это и записывает граф). */
    private fun body(fastAllowed: Boolean) {
        // Широкая фаза на начало тика — в снимок (кусок 29): отброшенный тик Kotlin считает от неё, а не с полной перестройкой.
        if (contacts) gpu.broadphase.snapshot()
        gpu.chainTickBegin()
        gpu.tickBegin()
        gpu.momentumBegin()
        for (step in 0 until SUBSTEPS) {
            blocks(step); pairs(step); prepare(step); solve(); velocities(step, fastAllowed); cancel(step)
            gpu.markErrAt(step)
        }
        endTick()
    }

    /**
     * Начало тика и подшаги 0 until [steps] запусками по одному (без конца тика): тик дальше — у Kotlin с подшага [steps]
     * (событие посреди тика, DeviceTick.resumeDeviceTick). Мир залит заново ([start]) от начала тика.
     */
    fun tickTo(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean, steps: Int) {
        beginTick(input, joints)
        for (step in 0 until steps) {
            blocks(step); pairs(step); prepare(step); solve(); velocities(step, fastAllowed); cancel(step)
        }
        gpu.driver.streamSync(0L)
    }

    // --- тик графом CUDA ---

    /** Тиков с последней заливки ([start]): 0 — следующий тик первый после неё (свой граф: первая перестройка пар). */
    var ticksSinceStart = 0; private set
    /** Сколько раз граф тика записывался заново (для отчёта о цене). */
    var captures = 0L; private set
    /** Сверок графа после заливки, в которых пришлось поправить узлы, и сколько узлов поправлено всего (для отчёта о цене). */
    var graphsUpdated = 0L; private set
    var nodesUpdated = 0L; private set
    /** Сверок, после которых граф негоден (другие ядра или другое их число) и записывается заново (для отчёта о цене). */
    var graphsStale = 0L; private set
    private var gStream = 0L

    /** Граф тика одного вида: записанный граф, готовый к запуску, его запуски по порядку; сверен ли с последней заливки. */
    private class TickGraph(val graph: Long, val exec: Long, val trace: CudaDriver.LaunchTrace) { var checked = true }

    /** Графы тика по виду: ключ — первый ли тик после заливки (и как в нём перестраивается широкая фаза), липучки, быстрый проход. */
    private val graphs = HashMap<String, TickGraph>()

    /**
     * Тот же тик, что [tick], но его запуски записаны графом CUDA один раз и дальше проигрываются целиком: у каждого
     * запуска на Windows своя цена, а их ~150 на подшаг (замер 28.11: 100 тыс. частиц — 50 мс на тик запусками по одному).
     * Графов — по виду тика: первый тик после заливки (его первая перестройка пар — как решил Kotlin: полная или нет, с
     * неподвижной сеткой или без; признак полной ставит запуск в графе) и обычный; число липучек и быстрый проход — тоже в
     * ключе. Входы тика заливаются до графа, после графа — ожидание его конца (раз в тик: следующие входы перепишут то, что
     * он читает).
     *
     * Граф переживает заливку мира (кусок 25). Запись берёт у запуска только ядро, сетку, блок и значения аргументов, а память
     * карты (массивы мира, структуры в памяти констант) ядра читают уже при проигрывании. Поэтому после заливки граф годен,
     * если тик запустил бы те же ядра в том же порядке, — это и проверяет сверка ([checkGraph]): тик сухим прогоном, без
     * карты, запуск за запуском против записанных. Сетки и аргументы, сменившиеся с заливкой (вершин контура, пар среды,
     * связей, блоков стало больше или меньше), правятся прямо в готовом графе по узлу; другие ядра или другое их число —
     * граф записывается заново. Запись с instantiate стоила ~23 мс на тик мира игры, сверка — запуски с хоста без карты
     * (замер 28.11, CUDA_PORT.md).
     */
    fun tickGraph(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean) {
        val cu = gpu.driver
        gpu.tickInput(input); gpu.joints(joints)
        // Ждать — только поток по умолчанию (там вход тика), а не весь контекст: у других миров карты (этап 4, CudaWorlds) в
        // том же контексте идут свои графы, и ожидание контекста ставило бы миры в очередь.
        cu.streamSync(0L)
        val first = ticksSinceStart == 0 && contacts
        val key = (if (first) "F|$firstFull|$firstStatic|" else "R|") + "${joints.a.size}|$fastAllowed"
        var g = graphs[key]
        if (g != null && !g.checked) {
            if (checkGraph(g, fastAllowed)) {
                g.checked = true
                val fixed = cu.checkUpdated
                if (fixed == 0) graphsKept++ else { graphsUpdated++; nodesUpdated += fixed }
            } else { cu.graphExecDestroy(g.exec); cu.graphDestroy(g.graph); graphs.remove(key); g = null; graphsStale++ }
        }
        if (g == null) {
            if (gStream == 0L) gStream = cu.streamCreate()
            gpu.lerpsFixed = true
            cu.stream = gStream
            val trace = CudaDriver.LaunchTrace()
            cu.trace = trace
            cu.beginCapture(gStream)
            var graph = 0L
            try { body(fastAllowed) } finally {
                graph = cu.endCapture(gStream); cu.stream = 0L; gpu.lerpsFixed = false; cu.trace = null
            }
            trace.nodes = cu.graphChain(graph, trace.n)
            g = TickGraph(graph, cu.graphInstantiate(graph), trace)
            graphs[key] = g
            captures++
        } else if (first) firstUpdate = false // без записи хост не прошёл первую перестройку пар — отметить, что она была
        cu.graphLaunch(g.exec, gStream)
        cu.streamSync(gStream)
        ticksSinceStart++
    }

    /**
     * Сверка графа [g] сухим прогоном (CudaDriver.beginCheck): [body] — те же решения хоста и те же запуски, что при записи,
     * но на карту ничего не идёт, а узлы со сменившимися сеткой или аргументами правятся в готовом графе. То, что body
     * меняет на хосте как тик (направления обхода блоков и касаний, первая перестройка пар), возвращается как было: дальше
     * тик либо проиграет сверенный граф, либо запишет новый с того же состояния. false — граф негоден.
     */
    private fun checkGraph(g: TickGraph, fastAllowed: Boolean): Boolean {
        val cu = gpu.driver
        val keepBackwards = backwards; val keepFirst = firstUpdate; val keepChain = gpu.chainDirection
        gpu.lerpsFixed = true
        cu.beginCheck(g.trace, g.exec)
        var ok = false
        try { body(fastAllowed) } finally { ok = cu.endCheck(); gpu.lerpsFixed = false }
        backwards = keepBackwards; firstUpdate = keepFirst; gpu.chainDirection = keepChain
        return ok
    }

    /** Время [ticks] тиков графом по событиям карты на потоке графа (вместе с заливкой входов), мс на тик. */
    fun timedGraph(ticks: Int, input: TickInputExport, joints: JointsExport, fastAllowed: Boolean): Double {
        val cu = gpu.driver
        tickGraph(input, joints, fastAllowed) // граф записан
        tickGraph(input, joints, fastAllowed) // и обычный (после первого тика после заливки)
        val s = gStream
        val a = cu.event(); val b = cu.event()
        try {
            cu.stream = s; cu.record(a); cu.stream = 0L
            repeat(ticks) { tickGraph(input, joints, fastAllowed) }
            cu.stream = s; cu.record(b); cu.stream = 0L
            cu.waitEvent(b)
            return cu.elapsedMs(a, b).toDouble() / ticks
        } finally { cu.destroyEvent(a); cu.destroyEvent(b) }
    }

    private fun dropGraphs() {
        val cu = gpu.driver
        for (g in graphs.values) { cu.graphExecDestroy(g.exec); cu.graphDestroy(g.graph) }
        graphs.clear()
    }

    /** Освободить поток и графы. */
    fun close() { dropGraphs(); gpu.driver.streamDestroy(gStream); gStream = 0L }

    // Части тика по порядку solveTick — отдельно, чтобы сверка могла звать их в точках ловушки Kotlin внутри подшага.

    /** Начало тика: входы, давление касаний тика с нуля, положения для среды, учёт импульса с липучками. */
    fun beginTick(input: TickInputExport, joints: JointsExport) {
        gpu.tickInput(input)
        gpu.joints(joints)
        gpu.chainTickBegin()
        gpu.tickBegin()
        gpu.momentumBegin()
    }

    /** Подшаг: плавность мышц и роста, обход блоков (с липучками и общим пределом). */
    fun blocks(step: Int) {
        gpu.substepLerps(step)
        backwards = !backwards
        gpu.iteration(backwards, step % SLOW_CONSTRAINT_PERIOD == 0)
    }

    private var updateNow = false

    /** Подшаг: список пар — на чётных подшагах (без событий контур тот же); первая перестройка — как решил Kotlin. */
    fun pairs(step: Int) {
        updateNow = false
        if (!contacts) return
        updateNow = step % 2 == 0
        val full = if (firstUpdate) firstFull else alwaysFull
        val static = firstUpdate && firstStatic
        if (updateNow) firstUpdate = false
        gpu.chainPairs(updateNow, full, static)
    }

    /** Подшаг: CCD, пробой, сборка касаний, учёт импульса. */
    fun prepare(step: Int) { if (contacts) gpu.chainPrepare(updateNow) }

    /** Подшаг: решение касаний с упорами, события. */
    fun solve() { if (contacts) gpu.chainSolve() }

    /** Подшаг: ориентация контура, скорости с отскоком; на последнем — вязкость и среда. */
    fun velocities(step: Int, fastAllowed: Boolean) {
        val last = step == SUBSTEPS - 1
        gpu.contactStage()
        val fast = fastAllowed && !last
        if (fast) { gpu.chainMarkTouched(); gpu.velocityBegin(true) } else gpu.velocityBegin(false)
        gpu.chainRestitution()
        if (last) { gpu.viscosity(); gpu.normalDrag() }
        if (fast) gpu.velocityEnd(false, onlyTouched = true) else gpu.velocityEnd(last)
    }

    /** Подшаг: на последнем — снятие импульса с потолком скорости. */
    fun cancel(step: Int) { if (step == SUBSTEPS - 1) gpu.momentumCancel() }

    /** Конец тика: пластичность. */
    fun endTick() { gpu.plasticity() }

    /**
     * Тик с замером частей по событиям карты: к [ms] прибавляются начало тика, обход блоков, пары, подготовка касаний,
     * решение касаний, скорости со снятием импульса, конец тика (по всем подшагам). События сами стоят микросекунды.
     */
    fun tickProfiled(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean, ms: DoubleArray) {
        val marks = ArrayList<Pair<Int, Long>>()
        fun mark(part: Int) { marks.add(part to gpu.stamp()) }
        mark(-1)
        beginTick(input, joints); mark(0)
        for (step in 0 until SUBSTEPS) {
            blocks(step); mark(1); pairs(step); mark(2); prepare(step); mark(3); solve(); mark(4)
            velocities(step, fastAllowed); cancel(step); mark(5)
        }
        endTick(); mark(6)
        for (k in 1 until marks.size) ms[marks[k].first] += gpu.elapsed(marks[k - 1].second, marks[k].second).toDouble()
        for ((_, ev) in marks) gpu.dropStamp(ev)
    }

    /** Широкой фазе не хватило места в этом тике (итоги урезаны, тик испорчен). */
    fun overflow(): Boolean = contacts && gpu.broadphase.overflow()

    companion object {
        /**
         * Хэш физики, как часть PhysicsWorld в StateHash (WorldPhysics.hash: FNV по 32-битным словам — число частиц, затем
         * x, y, vx, vy каждой побитово). Начала координат и липучек игры у мира стенда нет — они в хэш не идут.
         */
        fun physicsHash(px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray, n: Int): Long {
            var x = word(-0x340d631b7bdddcdbL, n)
            for (i in 0 until n) {
                x = long(x, px[i].toRawBits().toLong()); x = long(x, py[i].toRawBits().toLong())
                x = long(x, vx[i].toRawBits().toLong()); x = long(x, vy[i].toRawBits().toLong())
            }
            return x
        }

        private const val PRIME = 0x100000001b3L
        private fun byte(h: Long, v: Int): Long = (h xor (v.toLong() and 0xFF)) * PRIME
        private fun int(h: Long, v: Int): Long = byte(byte(byte(byte(h, v), v ushr 8), v ushr 16), v ushr 24)
        private fun word(h: Long, v: Int): Long = (h xor (v.toLong() and 0xFFFFFFFFL)) * PRIME
        private fun long(h: Long, v: Long): Long = int(int(h, v.toInt()), (v ushr 32).toInt())
    }
}
