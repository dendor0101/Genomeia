package io.github.some_example_name.physics

/** Индексы по блокам без объектов на ограничение. В горячем обходе читается один
 * Int на запись; ещё два Int нужны удалению/переносу по месту. 12 байт/ограничение,
 * около 3,1 МиБ на 269k связей; сами списки блока из 512 клеток — единицы КиБ.
 * Порядок внутри блока соответствует исходному списку до локальных изменений.
 */
class BlockIndex(capacity: Int, blocks: Int, donor: BlockIndex? = null) {
    var head = IntArray(blocks) { -1 }; private set
    var tail = IntArray(blocks) { -1 }; private set
    // ДОНОР — как у DenseBlockIndex (перенос блоков при уплотнении, 30.11.2026): массивы по номерам прежнего индекса,
    // заполненные как у нового; прежний после этого не читается (списки, которые перенос читает, он собирает до того).
    var next: IntArray = donor?.next?.takeIf { it.size >= capacity }?.also { java.util.Arrays.fill(it, -1) } ?: IntArray(capacity) { -1 }; private set
    var prev: IntArray = donor?.prev?.takeIf { it.size >= capacity }?.also { java.util.Arrays.fill(it, -1) } ?: IntArray(capacity) { -1 }; private set
    var owner: IntArray = donor?.owner?.takeIf { it.size >= capacity }?.also { java.util.Arrays.fill(it, -1) } ?: IntArray(capacity) { -1 }; private set

    /**
     * Плотная копия списка блока для счётного обхода (пределы длины, четыре прохода за подшаг):
     * пересобирается только после правок блока. Блок обходит один воркер, поэтому гонки нет.
     */
    private var denseItems = Array(blocks) { IntArray(0) }
    private var denseDirty = BooleanArray(blocks) { true }
    var denseCount = IntArray(blocks); private set

    // ПОРЯДОК ПО ЦВЕТАМ (закон с 27.11, BodyState.colorOrderOn, ColorOrder.kt): номера блока по цветам, пересобираются лениво после
    // любой правки блока (те же места, что denseDirty). Блок обходит один воркер, поэтому гонки нет.
    private var colorItems = Array(blocks) { IntArray(0) }
    var colorCount = IntArray(blocks); private set
    private var colorStale = BooleanArray(blocks) { true }

    /**
     * Набор, куда после сборки дописали номер меньше хвостового (новый край контура, изгиб, кость…): полная сборка
     * кладёт номера по возрастанию, и дописывание тела вместо неё выравнивает такие наборы ([sortUnsorted]) —
     * задача «без пересборок мира», 28.11.2026.
     */
    private var unsorted = BooleanArray(blocks)
    private var unsortedList = IntArray(16)
    private var unsortedN = 0

    /** Версия набора — растёт на любой смене состава, порядка или номера набора (выгрузка на карту, CUDA). На счёт не влияет. */
    var bucketVersion = IntArray(blocks); private set

    /**
     * Наборы швов [oldSeam, oldBuckets) — на [delta] номеров дальше, всего наборов [newBuckets] (дописанное тело).
     * Владельцы элементов сдвинутых наборов переписываются.
     */
    fun shiftBuckets(oldSeam: Int, oldBuckets: Int, delta: Int, newBuckets: Int) {
        val h = head.copyOf(newBuckets); val t = tail.copyOf(newBuckets)
        java.util.Arrays.fill(h, oldBuckets, newBuckets, -1); java.util.Arrays.fill(t, oldBuckets, newBuckets, -1)
        val di = denseItems.copyOf(newBuckets); val dd = denseDirty.copyOf(newBuckets); val dc = denseCount.copyOf(newBuckets)
        val ci = colorItems.copyOf(newBuckets); val cc = colorCount.copyOf(newBuckets); val cs = colorStale.copyOf(newBuckets)
        val us = unsorted.copyOf(newBuckets)
        val ver = bucketVersion.copyOf(newBuckets)
        for (b in oldBuckets until newBuckets) ver[b]++
        if (delta > 0) for (b in oldBuckets - 1 downTo oldSeam) {
            val nb = b + delta
            h[nb] = h[b]; t[nb] = t[b]; di[nb] = di[b]; dd[nb] = dd[b]; dc[nb] = dc[b]
            ci[nb] = ci[b]; cc[nb] = cc[b]; cs[nb] = cs[b]; us[nb] = us[b]; ver[nb] = ver[b] + 1
            h[b] = -1; t[b] = -1; di[b] = null; dd[b] = true; dc[b] = 0; ci[b] = null; cc[b] = 0; cs[b] = true; us[b] = false
            ver[b]++
            var c = h[nb]
            while (c >= 0) { owner[c] = nb; c = next[c] }
        }
        for (b in 0 until newBuckets) {
            if (di[b] == null) { di[b] = IntArray(0); dd[b] = true }
            if (ci[b] == null) { ci[b] = IntArray(0); cs[b] = true }
        }
        @Suppress("UNCHECKED_CAST")
        denseItems = di as Array<IntArray>
        @Suppress("UNCHECKED_CAST")
        colorItems = ci as Array<IntArray>
        head = h; tail = t; denseDirty = dd; denseCount = dc; colorCount = cc; colorStale = cs; unsorted = us; bucketVersion = ver
        for (k in 0 until unsortedN) if (unsortedList[k] >= oldSeam) unsortedList[k] += delta
    }

    /**
     * Списки наборов, куда дописывали не по возрастанию, — по возрастанию номеров (как их кладёт полная сборка).
     * Плотная копия и раскраска таких наборов — заново.
     */
    fun sortUnsorted() {
        var scratch = IntArray(16)
        for (k in 0 until unsortedN) {
            val b = unsortedList[k]
            if (!unsorted[b]) continue
            unsorted[b] = false
            var size = 0
            var c = head[b]
            while (c >= 0) {
                if (size == scratch.size) scratch = scratch.copyOf(size * 2)
                scratch[size++] = c; c = next[c]
            }
            java.util.Arrays.sort(scratch, 0, size)
            var p = -1
            for (q in 0 until size) {
                val id = scratch[q]
                prev[id] = p
                if (p < 0) head[b] = id else next[p] = id
                p = id
            }
            if (p >= 0) { next[p] = -1; tail[b] = p }
            denseDirty[b] = true; colorStale[b] = true; bucketVersion[b]++
        }
        unsortedN = 0
    }

    fun colorStale(block: Int): Boolean = colorStale[block]
    fun colorItems(block: Int): IntArray = colorItems[block]
    /** Место под [size] номеров блока по цветам (старые затираются). */
    fun colorTarget(block: Int, size: Int): IntArray {
        if (colorItems[block].size < size) colorItems[block] = IntArray(size * 2)
        return colorItems[block]
    }
    fun colorDone(block: Int, live: Int) { colorCount[block] = live; colorStale[block] = false }

    fun dense(block: Int): IntArray {
        if (denseDirty[block]) {
            var size = 0
            var c = head[block]
            while (c >= 0) { size++; c = next[c] }
            if (denseItems[block].size < size) denseItems[block] = IntArray(size * 2)
            val items = denseItems[block]
            var k = 0
            c = head[block]
            while (c >= 0) { items[k++] = c; c = next[c] }
            denseCount[block] = size
            denseDirty[block] = false
        }
        return denseItems[block]
    }

    fun clear() {
        head.fill(-1); tail.fill(-1); owner.fill(-1); denseDirty.fill(true); colorStale.fill(true)
        unsorted.fill(false); unsortedN = 0
        for (b in bucketVersion.indices) bucketVersion[b]++
    }

    fun add(id: Int, block: Int) {
        if (id >= owner.size) grow(id + 1)
        if (owner[id] >= 0) return
        val last = tail[block]
        if (last >= 0 && id < last && !unsorted[block]) {
            unsorted[block] = true
            if (unsortedN == unsortedList.size) unsortedList = unsortedList.copyOf(unsortedN * 2)
            unsortedList[unsortedN++] = block
        }
        owner[id] = block; next[id] = -1; prev[id] = tail[block]
        denseDirty[block] = true; colorStale[block] = true; bucketVersion[block]++
        if (tail[block] < 0) head[block] = id else next[tail[block]] = id
        tail[block] = id
    }

    fun remove(id: Int) {
        // Номера за концом ещё не было в индексе (add наращивает, remove — нет): так новое
        // ребро контура вынимается перед вставкой у мира, чьё первое тело — пул без рёбер.
        if (id >= owner.size) return
        val block = owner[id]
        if (block < 0) return
        denseDirty[block] = true; colorStale[block] = true; bucketVersion[block]++
        val p = prev[id]; val q = next[id]
        if (p < 0) head[block] = q else next[p] = q
        if (q < 0) tail[block] = p else prev[q] = p
        owner[id] = -1
    }

    /** Уплотнение существующих рабочих массивов: меняется ID, не место в обходе. */
    fun move(from: Int, to: Int) {
        if (from == to) return
        remove(to)
        val block = owner[from]
        if (block < 0) return
        denseDirty[block] = true; colorStale[block] = true; bucketVersion[block]++
        owner[to] = block; prev[to] = prev[from]; next[to] = next[from]
        if (prev[to] < 0) head[block] = to else next[prev[to]] = to
        if (next[to] < 0) tail[block] = to else prev[next[to]] = to
        owner[from] = -1
        // Новый номер на старом месте может встать не по возрастанию (место контура, перенесённое на удалённое).
        val p = prev[to]; val q = next[to]
        if (((p >= 0 && p > to) || (q >= 0 && q < to)) && !unsorted[block]) {
            unsorted[block] = true
            if (unsortedN == unsortedList.size) unsortedList = unsortedList.copyOf(unsortedN * 2)
            unsortedList[unsortedN++] = block
        }
    }

    /**
     * [move] номеров [from, from + len) на [to, to + len) по возрастанию — перенумерация списков без смены порядка
     * (BodyState.relabelPackDeferred, 29.11.2026). Те же действия в том же порядке, что поштучные вызовы; массивы — в
     * локальных до цикла (ArrayHeaders.kt). Место t пусто (remove — как у move), поэтому соседи f — не t.
     */
    fun moveRun(from: Int, to: Int, len: Int) {
        if (from == to) return
        val owner = owner; val prev = prev; val next = next; val head = head; val tail = tail
        val denseDirty = denseDirty; val colorStale = colorStale; val bucketVersion = bucketVersion
        lengthsBeforeLoop(owner.size or prev.size or next.size or head.size or tail.size or denseDirty.size or
            colorStale.size or bucketVersion.size)
        for (j in 0 until len) {
            val f = from + j; val t = to + j
            if (t < owner.size && owner[t] >= 0) remove(t)
            val block = owner[f]
            if (block < 0) continue
            denseDirty[block] = true; colorStale[block] = true; bucketVersion[block]++
            val p = prev[f]; val q = next[f]
            owner[t] = block; prev[t] = p; next[t] = q
            if (p < 0) head[block] = t else next[p] = t
            if (q < 0) tail[block] = t else prev[q] = t
            owner[f] = -1
            if (((p >= 0 && p > t) || (q >= 0 && q < t)) && !unsorted[block]) {
                unsorted[block] = true
                if (unsortedN == unsortedList.size) unsortedList = unsortedList.copyOf(unsortedN * 2)
                unsortedList[unsortedN++] = block
            }
        }
    }

    private fun grow(need: Int) {
        val old = owner.size
        val size = maxOf(need, maxOf(16, old * 2))
        owner = owner.copyOf(size); owner.fill(-1, old, size)
        next = next.copyOf(size); prev = prev.copyOf(size)
    }
}

/** Блоки непрерывных исходных индексов внутри организма. Новых индексов частиц
 * и копий координат нет. Ограничение целиком принадлежит одному блоку либо
 * общей стадии швов; соседние блоки не пишут друг другу во внутренней стадии.
 * 1000 клеток: px/py/invMass — 23,4 КиБ, вместе со связями/площадями больше L1,
 * но меньше обычного L2. Контактные барьеры остаются общими.
 */
class ConstraintBlocks(n: Int, bodyOf: IntArray, private val blockSize: Int,
                       linkCapacity: Int, triangleCapacity: Int, boneCount: Int,
                       /**
                        * Раскладка прежнего мира, чьи массивы по номерам переходят сюда (перенос блоков при уплотнении,
                        * BlockTransfer.kt, 30.11.2026): разбиение частиц пишется поверх прежнего, места треугольников и списки
                        * изгибов, створок, мест контура и пределов заполняются заново, индексы связей и площадей — см.
                        * DenseBlockIndex. После этого прежняя раскладка не читается. null — всё заново (полная сборка).
                        */
                       donor: ConstraintBlocks? = null) : Cloneable {
    var particleBlock: IntArray = donor?.particleBlock?.takeIf { it.size >= n } ?: IntArray(n); private set
    /** Частицы блока b — [firstParticle[b], firstParticle[b + 1]). Шов своих частиц не имеет. */
    var firstParticle: IntArray; private set
    var blockCount: Int; private set
    /** Первый набор швов; наборы швов — [seam, buckets), свой на организм из нескольких блоков. */
    var seam: Int; private set
    /** Всего наборов ограничений: блоки и наборы швов. */
    var buckets: Int; private set
    /** Набор швов тела, которому принадлежит блок. */
    var seamBucket: IntArray; private set
    /** Порядковый номер тела по блокам: блоки одного тела идут подряд. */
    var bodyRunOf: IntArray; private set
    var bodyRuns: Int; private set
    /** Блоки тел, которым нельзя параллельный обход (BodyState.computeSerialBlocks): их считает один поток, остальных — воркеры. */
    var serialBlock: BooleanArray; private set
    var serialBlocks = 0
    val links: DenseBlockIndex
    val areas: DenseBlockIndex
    val limits: BlockIndex
    val bones: BlockIndex
    val bends: BlockIndex
    val flaps: BlockIndex
    /** Рёбра контура (LocalBoundaryConstraints) по блокам: ориентации со спящими. */
    val edges: BlockIndex
    var triangleSlot: IntArray = donor?.triangleSlot?.takeIf { it.size >= triangleCapacity }?.also { java.util.Arrays.fill(it, -1) }
        ?: IntArray(triangleCapacity) { -1 }; private set

    // --- ПРОДОЛЖЕНИЕ РАЗБИЕНИЯ (дописывание тела, задача «без пересборок мира», 28.11.2026) ---
    // Состояние разбиения на последней частице: appendParticles продолжает тот же цикл на дописанных частицах, и
    // выходит то же, что дала бы полная сборка — номера кусков и блоков идут подряд, прежние частицы блоков не меняют.
    /** Частиц в последнем блоке. */
    private var tailSize = 0
    /** Кусок (bakedBodies) последней частицы и одиночка ли он. */
    private var tailBody = -1
    private var tailSingle = false
    /** Кусков всего: дописанные получают номера дальше. */
    var bodyLabels = 0; private set
    /** Наборов швов, выданных телам из нескольких блоков (первый совпадает с общим seam). */
    private var seamSets = 0
    private var limitQueue: IntArray = donor?.limitQueue?.takeIf { it.size >= linkCapacity } ?: IntArray(linkCapacity)
    private var activeLimitBlock = -1
    private var queueSize = 0

    /**
     * Порядок по цветам (закон с 27.11, BodyState.colorOrderOn, ColorOrder.kt): занятые цвета частицы при раскраске набора, по
     * биту на цвет; между раскрасками — нули. Наборы, которые раскрашиваются одновременно (блоки одной чётности, швы
     * разных тел, острова), частиц не делят, поэтому массив общий. При COLOR_ORDER=0 пустой.
     */
    var colorMask: LongArray = donor?.colorMask ?: LongArray(0)
        private set

    /** Включить порядок по цветам на мире из [n] частиц. Только при сборке раскладки, в одном потоке. */
    fun enableColors(n: Int) {
        // Маска между раскрасками — нули: от донора годится любая не короче (перенос блоков, 30.11.2026).
        if (colorMask.size < n) colorMask = LongArray(n)
        links.enableColors(); areas.enableColors()
    }

    /**
     * ДОПИСАТЬ ЧАСТИЦЫ [n0, n) (тело в конце мира; задача «без пересборок мира», 28.11.2026) — тем же циклом
     * разбиения, что в init, с того места, где он остановился: блоки, их первые частицы, наборы швов и прогоны тел.
     * [bodyOf] — куски дописанных частиц (bakedBodies) по месту i − n0, номера с [bodyLabels]; [labelsEnd] — конец
     * номеров. Старые блоки не меняются (последний может вырасти, если и он, и новые — одиночки); наборы швов
     * сдвигаются на число новых блоков во всех индексах. Возвращает прежнее число блоков.
     */
    fun appendParticles(n0: Int, n: Int, bodyOf: IntArray, labelsEnd: Int): Int {
        layoutVersion++
        val base = bodyLabels
        val bodySize = IntArray(labelsEnd - base)
        for (i in n0 until n) bodySize[bodyOf[i - n0] - base]++
        if (particleBlock.size < n) particleBlock = particleBlock.copyOf(maxOf(n, particleBlock.size * 2))
        val oldBlocks = blockCount; val oldSeam = seam; val oldBuckets = buckets
        var block = blockCount - 1; var size = tailSize; var body = tailBody; var prevSingle = tailSingle
        for (i in n0 until n) {
            val o = bodyOf[i - n0]
            val single = bodySize[o - base] == 1
            if (size == blockSize || (o != body && !(single && prevSingle))) { block++; size = 0 }
            body = o; prevSingle = single
            particleBlock[i] = block; size++
        }
        tailSize = size; tailBody = body; tailSingle = prevSingle; bodyLabels = labelsEnd
        val newBlocks = block + 1
        val delta = newBlocks - oldBlocks
        firstParticle = firstParticle.copyOf(newBlocks + 1)
        for (i in n - 1 downTo n0) if (particleBlock[i] >= oldBlocks) firstParticle[particleBlock[i]] = i
        firstParticle[newBlocks] = n
        // Наборы швов и прогоны новых блоков; номера наборов швов старых блоков — на delta дальше.
        val newSeam = newBlocks
        seamBucket = seamBucket.copyOf(newBlocks); bodyRunOf = bodyRunOf.copyOf(newBlocks)
        for (b in 0 until oldBlocks) seamBucket[b] += delta
        val orgBlocks = IntArray(labelsEnd - base)
        for (b in oldBlocks until newBlocks) orgBlocks[bodyOf[firstParticle[b] - n0] - base]++
        val orgSeam = IntArray(labelsEnd - base) { -1 }
        val orgRun = IntArray(labelsEnd - base) { -1 }
        // Первое тело из нескольких блоков в мире получает общий набор seam (так нумерует и init): его сегмент до
        // этого пуст, и раскладывать его можно как новый.
        appendedSeamFrom = if (seamSets == 0) newSeam else oldBuckets + delta
        for (b in oldBlocks until newBlocks) {
            val o = bodyOf[firstParticle[b] - n0] - base
            if (orgRun[o] < 0) { orgRun[o] = bodyRuns++; orgSeam[o] = if (orgBlocks[o] > 1) newSeam + seamSets++ else newSeam }
            seamBucket[b] = orgSeam[o]; bodyRunOf[b] = orgRun[o]
        }
        serialBlock = serialBlock.copyOf(newBlocks)
        val newBuckets = newSeam + maxOf(1, seamSets)
        blockCount = newBlocks; seam = newSeam; buckets = newBuckets
        val v = layoutVersion - 1
        if (shiftLog.size < 4 * v + 4) shiftLog = shiftLog.copyOf(maxOf(4 * v + 4, 2 * shiftLog.size))
        shiftLog[4 * v] = oldSeam; shiftLog[4 * v + 1] = oldBuckets; shiftLog[4 * v + 2] = delta; shiftLog[4 * v + 3] = newBuckets
        links.shiftBuckets(oldSeam, oldBuckets, delta, newBuckets)
        areas.shiftBuckets(oldSeam, oldBuckets, delta, newBuckets)
        for (index in arrayOf(limits, bones, bends, flaps, edges)) index.shiftBuckets(oldSeam, oldBuckets, delta, newBuckets)
        // По наборам: сдвиг швов, новые — пустые.
        fun shifted(a: IntArray, fill: Int): IntArray {
            val r = IntArray(newBuckets) { fill }
            a.copyInto(r, 0, 0, oldSeam)
            a.copyInto(r, oldSeam + delta, oldSeam, oldBuckets)
            return r
        }
        bucketScope = shifted(bucketScope, -1)
        nearCount = shifted(nearCount, 0)
        nearItems = Array(newBuckets) { b ->
            when {
                b < oldSeam -> nearItems[b]
                b >= oldSeam + delta && b < oldBuckets + delta -> nearItems[b - delta]
                else -> IntArray(0)
            }
        }
        awake = awake.copyOf(newBlocks + 1)
        for (b in oldBlocks..newBlocks) awake[b] = 0
        return oldBlocks
    }

    /** Первый набор швов, куда могут лечь связи дописанного тела (appendParticles): дальше — только новые. */
    var appendedSeamFrom = 0; private set

    /**
     * Версия самой раскладки (блоки, наборы, particleBlock, seamBucket): растёт на дописывании частиц. Полная сборка
     * заводит новый объект. Для выгрузки на карту (CUDA); на счёт не влияет.
     */
    var layoutVersion = 0; private set

    /**
     * Сдвиги наборов по дописываниям тел (appendParticles) — для кэшей выгрузки на карту по номеру набора (StepsCache, планы
     * наборов на карте; задание автора 29.11 «новое тело на карте — по кускам»): запись версии v — (oldSeam, oldBuckets,
     * delta, newBuckets) того дописывания, после которого версия стала v + 1. Наборы швов [oldSeam, oldBuckets) уехали на
     * delta номеров дальше, и при delta > 0 их версия (bucketVersion) выросла ровно на 1 (shiftBuckets); новые наборы — с
     * новыми версиями. Кэш переносит план набора вместе с ним, а не считает заново. 16 байт на дописанное тело; на счёт не
     * влияет.
     */
    private var shiftLog = IntArray(32)

    /** Сдвиги наборов от версии раскладки [from] до нынешней — по четыре числа на дописывание; null — такой версии не было. */
    fun shiftsSince(from: Int): IntArray? = if (from in 0..layoutVersion) shiftLog.copyOfRange(4 * from, 4 * layoutVersion) else null

    /** Порядок по цветам: маска частиц на мир из [n] частиц (дописывание; раскраска прежних наборов остаётся). */
    fun growColorMask(n: Int) {
        // С запасом ёмкости (Capacity.kt): маска между раскрасками — нули, прежде копировалась точно под n на каждом теле.
        if (colorMask.isNotEmpty() && colorMask.size < n) colorMask = colorMask.copyOf(grownCapacity(colorMask.size, n))
    }

    /** Ёмкость triangleSlot по номерам треугольников описания (дописывание). */
    fun growTriangleSlots(capacity: Int) {
        if (triangleSlot.size >= capacity) return
        val old = triangleSlot.size
        triangleSlot = triangleSlot.copyOf(capacity).also { java.util.Arrays.fill(it, old, capacity, -1) }
    }

    /** Списки у порога набора [bucket] пусты, как после сборки (nearCount.fill(0) в initializeConstraintBlocks). */
    fun clearNear(bucket: Int) { nearCount[bucket] = 0 }

    init {
        // Организмы из одной частицы (каждая частица стенки, свободные частицы) идут подряд
        // в общий блок до blockSize. Раньше каждый был своим блоком: в мире 256×256 с
        // девятью листьями 2075 блоков вместо 30, тысяча крошечных задач на чётность через
        // общий курсор 64 раза за тик. Замер 05.11 (perfCheck -Psleep=0, 9 листьев, 8 воркеров):
        // 28.4 → 22.6–23.2 мс/тик, один лист 11.5 → 7.7, один поток 97 → 87. Связей внутри
        // одиночного организма нет, спящая одиночная частица в integrateRange — пустая работа.
        // Числа мира меняются только сдвигом чётности следующих блоков: старая запись,
        // проигранная с подогнанной чётностью, сошлась побитово (bugReplayCheck, 10 361 сверка).
        var maxBody = -1
        for (i in 0 until n) if (bodyOf[i] > maxBody) maxBody = bodyOf[i]
        val bodySize = IntArray(maxBody + 1)
        for (i in 0 until n) if (bodyOf[i] >= 0) bodySize[bodyOf[i]]++
        var block = -1; var size = blockSize; var body = -1; var prevSingle = false
        for (i in 0 until n) {
            val o = bodyOf[i]
            val single = o >= 0 && bodySize[o] == 1
            if (size == blockSize || (o != body && !(single && prevSingle))) { block++; size = 0 }
            body = o; prevSingle = single
            particleBlock[i] = block; size++
        }
        tailSize = size; tailBody = body; tailSingle = prevSingle; bodyLabels = maxBody + 1
        blockCount = block + 1; seam = blockCount
        // Блок — непрерывный диапазон индексов: номер растёт только вперёд по частицам.
        firstParticle = IntArray(blockCount + 1)
        for (i in n - 1 downTo 0) firstParticle[particleBlock[i]] = i
        firstParticle[blockCount] = n
        // Швы — свой набор у каждого тела из нескольких блоков: тела не делят частиц,
        // поэтому их швы считаются параллельно, а порядок внутри тела прежний.
        //
        // НАБОР — НА ТЕЛО, А НЕ НА ПРОГОН ПОДРЯД ИДУЩИХ БЛОКОВ (25.11.2026, находка 42). Тело здесь — связный кусок
        // запечённого графа (bakedBodies), и его частицы не обязаны идти подряд: у генома из нескольких несвязанных
        // кусков (такие есть среди геномов игроков в библиотеке тел) куски лежат вперемешку — 301, 302, 301, 302… —
        // а блок начинается на каждой смене тела. Пока набор выдавался на прогон подряд идущих блоков, у такого тела
        // их было несколько: двухблочный прогон получал свой набор, одноблочные — общий первый. Связи через границы
        // его блоков ложились в разные наборы, наборы швов идут по воркерам параллельно, и одни и те же частицы
        // правили два потока: сумма мира менялась от прогона к прогону (genomeBench, мир тел до 1000 клеток,
        // 8 воркеров — 74 общие частицы двух наборов). При блоках по 1000 все прогоны этого тела были одноблочными и
        // попадали в общий набор — детерминизм держался случаем. Прогон (bodyRunOf, для computeSerialBlocks) — тоже
        // на тело. У тела, лежащего подряд, наборы и их номера прежние: биты те же. Частицы без тела (-1) — в общем.
        seamBucket = IntArray(blockCount)
        bodyRunOf = IntArray(blockCount)
        val orgBlocks = IntArray(maxBody + 2)
        for (b in 0 until blockCount) orgBlocks[bodyOf[firstParticle[b]] + 1]++
        val orgSeam = IntArray(maxBody + 2) { -1 }
        val orgRun = IntArray(maxBody + 2) { -1 }
        var seams = 0; var runs = 0
        for (b in 0 until blockCount) {
            val o = bodyOf[firstParticle[b]] + 1
            if (orgRun[o] < 0) { orgRun[o] = runs++; orgSeam[o] = if (o > 0 && orgBlocks[o] > 1) seam + seams++ else seam }
            seamBucket[b] = orgSeam[o]; bodyRunOf[b] = orgRun[o]
        }
        bodyRuns = runs
        seamSets = seams
        serialBlock = BooleanArray(blockCount)
        buckets = seam + maxOf(1, seams)
        links = DenseBlockIndex(linkCapacity, buckets, donor?.links)
        limits = BlockIndex(linkCapacity, buckets, donor?.limits)
        areas = DenseBlockIndex(triangleCapacity, buckets, donor?.areas)
        bones = BlockIndex(boneCount, buckets)
        bends = BlockIndex(maxOf(n, 16), buckets, donor?.bends)
        flaps = BlockIndex(maxOf(n, 16), buckets, donor?.flaps)
        edges = BlockIndex(maxOf(n, 16), buckets, donor?.edges)
    }

    /**
     * Блоки каждой чётности: сначала самые тяжёлые. Блоки одной чётности независимы, так что
     * порядок раздачи не влияет на результат, а воркер, освободившийся последним, берёт
     * маленький блок вместо большого и барьер ждёт его меньше. Вес — частицы и ограничения
     * на момент сборки (разрывы его почти не меняют).
     */
    var dispatchOrder: Array<IntArray> = arrayOf(IntArray(0), IntArray(0))
        private set

    fun buildDispatchOrder() {
        dispatchOrder = Array(2) { parity ->
            val keys = LongArray((blockCount - parity + 1) / 2) { k ->
                val block = parity + 2 * k
                val weight = firstParticle[block + 1] - firstParticle[block] + links.liveCount[block] + areas.liveCount[block]
                ((Int.MAX_VALUE - weight).toLong() shl 32) or block.toLong()
            }
            keys.sort()
            IntArray(keys.size) { keys[it].toInt() }
        }
    }

    /**
     * Сколько бодрствующих частиц в блоке. Ноль — блок целиком спит, и решатель его
     * пропускает: все его частицы заморожены, двигать нечего. Ведёт BodySleep при
     * засыпании и пробуждении организма; шов не считается и не пропускается.
     */
    var awake = IntArray(blockCount + 1); private set

    /**
     * ОБЛАСТЬ ТИКА (острова, docs/physics/islands.md): номер области набора — -1 мир, k ≥ 0 остров k; и область,
     * которую сейчас обходят стадии ([scope]; [SCOPE_ALL] — все наборы, как без островов). Наборы чужой области
     * стадии пропускают, как спящий блок. Без островов все наборы в мире и обход прежний.
     */
    var bucketScope = IntArray(buckets) { -1 }; private set
    var scope = -1

    /** Обходит ли текущая область набор [b]: блок — бодрствующий и своей области, шов — своей области. */
    fun active(b: Int): Boolean {
        if (b < seam && awake[b] == 0) return false
        val sc = scope
        return sc == SCOPE_ALL || bucketScope[b] == sc
    }

    // --- ВИД ОСТРОВА (IslandRun.kt) ---
    // Остров считает воркер на своей копии раскладки: индексы наборов общие (остров пишет только свои наборы), а
    // область, очередь пределов блока и состояние общего прохода пределов — свои. Обход «по всем наборам» у вида
    // идёт по списку острова: его блоки по возрастанию и его шов. Тот же порядок, что у отбора active() по всем
    // наборам мира, но без прохода по чужим: островов сотни, наборов мира — тысячи.

    /** Блоки острова по возрастанию: [islandBlocks][islandFrom until islandTo]; null — вид мира, обход с active(). */
    internal var islandBlocks: IntArray? = null
        private set
    internal var islandFrom = 0
        private set
    internal var islandTo = 0
        private set
    /** Наборы швов острова по возрастанию: [islandSeams][islandSeamFrom until islandSeamTo] — по одному на его тело из нескольких блоков. */
    internal var islandSeams: IntArray = IntArray(0)
        private set
    internal var islandSeamFrom = 0
        private set
    internal var islandSeamTo = 0
        private set

    /** Копия раскладки для воркера островов. [prev] — его копия прошлого тика: её очереди переходят без выделения. */
    internal fun islandView(prev: ConstraintBlocks?): ConstraintBlocks {
        val v = clone() as ConstraintBlocks
        v.limitQueue = prev?.limitQueue ?: IntArray(64)
        v.passAdded = prev?.passAdded ?: IntArray(16)
        v.islandBlocks = null; v.islandSeamFrom = 0; v.islandSeamTo = 0
        v.resetPassState()
        return v
    }

    /** Вид обходит остров [k]: блоки blocks[from until to] и швы seams[seamFrom until seamTo]. Проходы — с нуля. */
    internal fun setIsland(k: Int, blocks: IntArray, from: Int, to: Int, seams: IntArray, seamFrom: Int, seamTo: Int) {
        scope = k; islandBlocks = blocks; islandFrom = from; islandTo = to
        islandSeams = seams; islandSeamFrom = seamFrom; islandSeamTo = seamTo
        resetPassState()
    }

    /** Очередь блока и общий проход пределов — как перед первым проходом (после отката острова — тоже). */
    private fun resetPassState() {
        activeLimitBlock = -1; queueSize = 0; limitPassOn = false; passAddedN = 0
    }

    override fun clone(): Any = super.clone()

    /** Наборы [from, to) по возрастанию, которые обходит текущая область (active): у вида острова — по его списку. */
    internal inline fun forActive(from: Int, to: Int, body: (Int) -> Unit) {
        val ib = islandBlocks
        if (ib == null) {
            for (b in from until to) if (active(b)) body(b)
            return
        }
        for (x in islandFrom until islandTo) { val b = ib[x]; if (b >= from && b < to && active(b)) body(b) }
        val seams = islandSeams
        for (x in islandSeamFrom until islandSeamTo) { val s = seams[x]; if (s >= from && s < to && active(s)) body(s) }
    }

    /** Блоки чётности [parity] по возрастанию, которые обходит текущая область: у вида острова — по его списку. */
    internal inline fun forActiveBlocks(parity: Int, body: (Int) -> Unit) {
        val ib = islandBlocks
        if (ib == null) {
            var b = parity
            while (b < blockCount) { if (active(b)) body(b); b += 2 }
            return
        }
        for (x in islandFrom until islandTo) { val b = ib[x]; if ((b and 1) == parity && active(b)) body(b) }
    }

    fun hasSeams(): Boolean {
        for (s in seam until buckets) if (links.liveCount[s] > 0 || areas.liveCount[s] > 0 ||
            limits.head[s] >= 0 || bones.head[s] >= 0 || bends.head[s] >= 0 || flaps.head[s] >= 0) return true
        return false
    }

    /**
     * Набор, в котором проецируется кость из частиц [ids]: её блок, а набор швов тела — если кость лежит в нескольких
     * блоках или до её частицы достаёт шов (почему — BoneSplit.placeBoneInBlocks). «Достаёт» — по графу [vertStart],
     * [vertOther] (запечённый граф тела: все рёбра, и порванные, и нерождённые) на две связи. Одно правило на весь
     * решатель.
     */
    fun boneBucket(ids: IntArray, vertStart: IntArray, vertOther: IntArray): Int {
        val home = particleBlock[ids[0]]
        for (i in ids) if (particleBlock[i] != home || nearOtherBlock(i, home, vertStart, vertOther)) return seamBucket[home]
        return home
    }

    /** Есть ли в двух связях графа от частицы [i] частица не из блока [block]. */
    private fun nearOtherBlock(i: Int, block: Int, start: IntArray, other: IntArray): Boolean {
        for (k in start[i] until start[i + 1]) {
            val u = other[k]
            if (particleBlock[u] != block) return true
            for (q in start[u] until start[u + 1]) if (particleBlock[other[q]] != block) return true
        }
        return false
    }

    fun blockOf(a: Int, b: Int): Int =
        if (particleBlock[a] == particleBlock[b]) particleBlock[a] else seamBucket[particleBlock[a]]

    fun blockOf(a: Int, b: Int, c: Int): Int {
        val block = blockOf(a, b)
        return if (block == particleBlock[c]) block else seamBucket[particleBlock[a]]
    }

    /**
     * СВЯЗИ КОНТУРА У ПОРОГА ПРЕДЕЛА ДЛИНЫ, по наборам: nearItems[набор][0 until nearCount[набор]].
     *
     * Предел длины проверялся трижды за подшаг по всем связям контура: в блоке сразу после связей, в блоке
     * после площадей и костей, общий проход после швов. Замер 10.11, 34 червя: на раннем проходе 79% связей
     * короче 0.97 предела, и из них к позднему проходу блока за предел уходит 0.1% нарушений. Поэтому ранний
     * проход (он идёт по всем) складывает сюда связи ближе запаса к порогу (LIMIT_NEAR_*), а поздний проход
     * блока идёт только по списку: впятеро меньше чтений. Пропущенное им нарушение снимает общий проход.
     *
     * ОБЩИЙ ПРОХОД ПО СПИСКУ — ОТВЕРГНУТО (10.11). К нему за предел уходит 0.3% нарушений, а на таране
     * медузы (physicsCheck) тела проходили друг сквозь друга: 11.9 связи за встречное тело при пороге 1, по
     * всему контуру — 0. Швы и кости через границу блока тянут связи уже после проходов блока, а общий
     * проход — последний перед контактами.
     *
     * Список собирается заново каждым ранним проходом блока и читается только поздним проходом того же блока
     * в том же подшаге. В состояние мира не входит, но его состав и порядок одинаковы при любом числе
     * воркеров: критерий в однопоточном (solveBlockLimits) и параллельном (solveBlockLimitsParallel)
     * сборщиках записан одинаково, связь события вносит доработка. Блок обходит один воркер; счётчик он пишет
     * один раз в конце прохода: соседние блоки одной чётности лежат в одной кэш-линии. Объём: ~6 тыс. связей
     * на 100k клеток — 25 КБ на весь мир.
     */
    var nearItems = Array(buckets) { IntArray(0) }; private set
    var nearCount = IntArray(buckets); private set

    /** Вдвое больше места в списке у порога набора [bucket]; первые [n] записей переносятся. */
    fun growNear(bucket: Int, n: Int): IntArray {
        val items = nearItems[bucket].copyOf(maxOf(16, n * 2))
        nearItems[bucket] = items
        return items
    }

    fun addNear(bucket: Int, c: Int) {
        val n = nearCount[bucket]
        val items = if (n == nearItems[bucket].size) growNear(bucket, n) else nearItems[bucket]
        items[n] = c; nearCount[bucket] = n + 1
    }

    // --- ОБЩИЙ ПРОХОД ПРЕДЕЛОВ ПО НАБОРАМ: НОВЫЕ КРАЯ — В ХВОСТ ПРОХОДА (25.11.2026, находка 42) ---
    // Разрыв открывает новые края контура, и они, скорее всего, натянуты. Сплошной список (BoundaryLinkLimits)
    // проверяет их в том же проходе: они дописаны в его конец. По наборам было непоследовательно: блок не видел
    // краёв, открытых своими же разрывами (его список снят до них), а шов видел края, открытые разрывами блоков, —
    // он обходится после их доработки. Стенд с одним телом шёл сплошным списком, игра — по наборам, и тест
    // «края, открытые разрывом, проверяются в том же проходе» (BoundaryLinkLimitsTest) обхода по наборам не видел.
    // Теперь правило одно: наборы обходят края начала прохода, открытые в проходе ждут его хвоста и идут после всех
    // наборов в порядке событий (solveLimitPassTail). Событие набора трогает только свой набор и швы, поэтому так же
    // выходит в одном потоке и с воркерами. Пометка — номер прохода у связи: сбрасывать нечего. События идут в
    // одном потоке (параллельный обход перед событием стоит).
    private var limitPassOn = false
    private var limitPassId = 0
    private var limitPassMark = IntArray(0)
    var passAdded = IntArray(16); private set
    var passAddedN = 0; private set

    fun beginLimitPass() { limitPassOn = true; limitPassId++; passAddedN = 0 }
    fun endLimitPass() { limitPassOn = false }

    /** Край [c] открыт разрывом этого прохода: наборы его пропускают, его проверит хвост прохода. */
    fun addedInPass(c: Int): Boolean = c < limitPassMark.size && limitPassMark[c] == limitPassId

    private fun notePassAdded(c: Int) {
        if (c >= limitPassMark.size) limitPassMark = limitPassMark.copyOf(maxOf(c + 1, limitPassMark.size * 2, 64))
        limitPassMark[c] = limitPassId
        if (passAddedN == passAdded.size) passAdded = passAdded.copyOf(passAddedN * 2)
        passAdded[passAddedN++] = c
    }

    fun addLimit(c: Int, a: Int, b: Int) {
        // Связь дописанного тела может быть за прежней ёмкостью индекса: add её нарастит.
        if (c < limits.owner.size && limits.owner[c] >= 0) return
        val block = blockOf(a, b)
        limits.add(c, block)
        if (limitPassOn) notePassAdded(c)
        // Новый край контура открыт разрывом и, скорее всего, натянут. Ранний проход своего блока проверит его
        // из очереди; поздний (очереди у него нет) — из списка у порога. Запись в список другого блока лишняя,
        // но безвредна: этот список либо соберёт заново его ранний проход, либо до следующего подшага не читают.
        if (activeLimitBlock == block) queuePush(c) else addNear(block, c)
    }

    /** Очередь не портится от удаления/добавления краёв внутри текущего прохода. */
    fun beginLimits(block: Int) {
        activeLimitBlock = block; queueSize = 0
        var c = limits.head[block]
        while (c >= 0) { queuePush(c); c = limits.next[c] }
    }

    /** Очередь мира рассчитана на все связи, у вида острова (islandView) она своя и растёт по месту. */
    private fun queuePush(c: Int) {
        if (queueSize == limitQueue.size) limitQueue = limitQueue.copyOf(maxOf(64, queueSize * 2))
        limitQueue[queueSize++] = c
    }

    fun limitCount(): Int = queueSize
    fun limitAt(slot: Int): Int = limitQueue[slot]
    fun endLimits() { activeLimitBlock = -1 }

    fun removeTriangle(id: Int) {
        val slot = triangleSlot[id]
        if (slot >= 0) { areas.remove(slot); triangleSlot[id] = -1 }
    }

    fun moveTriangle(from: Int, to: Int, id: Int) {
        areas.move(from, to); triangleSlot[id] = to
    }

    fun moveConstraint(from: Int, to: Int) {
        links.move(from, to); limits.move(from, to)
    }

    /**
     * Перенумерация куском (BodyState.relabelPackDeferred): [moveTriangle] для мест [from, from + len) → [to, to + len)
     * по возрастанию; [ids] — номера описания, уже на новых местах. Индекс площадей и место треугольника — разные
     * структуры, поэтому порядок «сначала все переносы, потом все места» итог не меняет.
     */
    fun moveTriangleRun(from: Int, to: Int, len: Int, ids: IntArray) {
        areas.moveRun(from, to, len)
        val slot = triangleSlot
        lengthsBeforeLoop(slot.size or ids.size)
        for (j in 0 until len) slot[ids[to + j]] = to + j
    }

    /** То же для связей: [moveConstraint] куском (связи и пределы — разные индексы). */
    fun moveConstraintRun(from: Int, to: Int, len: Int) {
        links.moveRun(from, to, len); limits.moveRun(from, to, len)
    }
}
