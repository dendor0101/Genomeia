package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.ContactPairsExport
import io.github.some_example_name.physics.IndexRuns
import io.github.some_example_name.physics.RefreshRanges
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.nio.ByteOrder

/**
 * ШИРОКАЯ ФАЗА КАСАНИЙ НА КАРТЕ (кусок 5и, docs/CUDA_PORT.md): BoundaryContacts.updateCandidates — ядра pairs.cuh над
 * состоянием из выгрузки (ContactPairsExport), адреса и константы — структура PairWorld в памяти констант ([writeWorld]).
 *
 * Итог Kotlin — упорядоченный по ключу (меньший номер, больший) список пар, поэтому для битов важно только множество пар:
 * карта строит его своими средствами — сетка как упорядоченные записи «ячейка → вершина» с двоичным поиском, уцелевшие
 * пары фильтром по порядку, новые — по перекладываемой вершине в порядке партнёра, слияние трёх упорядоченных списков по
 * рангу. Счётчики (подвижных, уехавших, записей, пар) живут на карте: запуски идут на место, лишние нити ничего не делают.
 */
class CudaBroadphase internal constructor(private val cu: CudaDriver, private val module: Long) : AutoCloseable {
    private fun fn(name: String) = cu.function(module, name)
    private val beginKernel = fn("bp_begin")
    private val staticCountKernel = fn("bp_static_count")
    private val staticWriteKernel = fn("bp_static_write")
    private val moversWriteKernel = fn("bp_movers_write")
    private val movedAllKernel = fn("bp_moved_all")
    private val movedFlagsKernel = fn("bp_moved_flags")
    private val movedWriteKernel = fn("bp_moved_write")
    private val anchorKernel = fn("bp_anchor")
    private val newEntriesKernel = fn("bp_new_entries")
    private val gridFlagsKernel = fn("bp_grid_flags")
    private val gridKeepKernel = fn("bp_grid_keep")
    private val queryKernel = fn("bp_query")
    private val pairFlagsKernel = fn("bp_pair_flags")
    private val pairKeepKernel = fn("bp_pair_keep")
    private val mergeKernel = fn("bp_merge")
    private val roomKernel = fn("bp_room")
    private val rollKernel = fn("bp_roll")
    private val probeKernel = fn("pair_probe")
    private val sortTilesKernel = fn("sort_tiles")
    private val sortMergeKernel = fn("sort_merge")
    private val sortCopyKernel = fn("sort_copy")
    private val merge2Kernel = fn("merge2")
    private val gscanTilesKernel = fn("gscan_tiles")
    private val gscanPartialsKernel = fn("gscan_partials")
    private val gscanApplyKernel = fn("gscan_apply")
    /** Суммы плиток многоблочного скана (gscan_*) — на наибольшее место сканируемых массивов. */
    private var dScanPart = 0L
    private var scanTiles = 1
    private val worldAddress: Long
    private val worldBytes: Long

    init {
        val (a, b) = cu.global(module, "P"); worldAddress = a; worldBytes = b
    }

    /** Память карты под заливки (кусок 17, UploadPool): место под записи и пары — сотни мегабайт нулей на миллионе частиц. */
    private val stage = UploadStage(cu, cu.function(module, "scatter_segments"))
    private val pool = UploadPool(cu, stage)

    /** Байт заливок широкой фазы: залито копией и сверено без заливки — для отчёта о цене (кусок 26). */
    internal val stagedBytes: Long get() = pool.copied
    internal val skippedBytes: Long get() = pool.skipped
    private var ex: ContactPairsExport? = null
    private var n = 0; private var verts = 0; private var oldN = 0
    private var roomEntries = 0; private var roomStatic = 0; private var roomPairs = 0
    private var dBpX = 0L; private var dBpY = 0L; private var dBpSweep = 0L
    private var dVflag = 0L; private var dVstart = 0L
    private var dMoverKey = 0L; private var dMoverAux = 0L; private var dMoverKey2 = 0L; private var dMoverAux2 = 0L
    private var dGKey = 0L; private var dGV = 0L; private var dGKey2 = 0L; private var dGV2 = 0L; private var dGFlag = 0L
    private var dGStart = 0L; private var dNCount = 0L; private var dNStart = 0L
    private var dNKey = 0L; private var dNV = 0L; private var dNKey2 = 0L; private var dNV2 = 0L
    private var dSKey = 0L; private var dSV = 0L; private var dSKey2 = 0L; private var dSV2 = 0L
    private var dPFlag = 0L; private var dPStart = 0L; private var dQNew = 0L; private var dQLow = 0L
    private var dQNewStart = 0L; private var dQLowStart = 0L; private var dLowKey = 0L; private var dLowKey2 = 0L
    private var dZero = 0L; private var dZero2 = 0L; private var dPairA = 0L; private var dPairB = 0L; private var dCount = 0L

    /**
     * Залить состояние широкой фазы до обновления (повторный вызов — с новыми массивами). Место под записи сеток и пары —
     * с запасом от нынешних чисел, но не меньше [minEntries], [minStatic], [minPairs]; не хватило — обновление повторяется
     * с нужным местом ([update]). Флаг 128 (ERR_BP_ROOM) — партнёров у одной клетки больше BP_CAND, 256 (ERR_BP_DUAL) —
     * клетка в обеих сетках сразу: поиск соседей на карте опирается на то, что у Kotlin так не бывает.
     *
     * Выгрузка с keep (кусок 30, цепочка тика): данные широкой фазы держит карта — привязки, подвижные, записи обеих сеток и
     * старые пары остаются в своих слотах пула (UploadPool.keep), их числа — с карты. Как у выгрузки Kotlin, при полной
     * перестройке подвижные, их сетка и старые пары пустые (числа — ноль: перестройка их не читает, а запись вершины, ушедшей
     * с контура, иначе осталась бы в сетке), неподвижная сетка — своя (keep только при годной, deviceKeepsBroadphase).
     */
    fun upload(x: ContactPairsExport, minEntries: Int = 0, minStatic: Int = 0, minPairs: Int = 0, resident: Boolean = false,
               patch: RefreshRanges? = null, grownFrom: java.util.IdentityHashMap<Any, Any>? = null) {
        val onCard = x.keep && resident
        val onCardCount = IntArray(COUNTS)
        if (onCard) {
            check(residentState && x.contactRadius.size == n) {
                "широкая фаза на карте не залита цепочкой или на другое число частиц ($n, а в мире ${x.contactRadius.size})"
            }
            cu.readInts(dCount, onCardCount)
            if (x.full) { onCardCount[MOVERS] = 0; onCardCount[GRID] = 0; onCardCount[OLD] = 0 }
        }
        pool.begin()
        pool.grownFrom = grownFrom
        ex = x
        n = x.contactRadius.size; verts = x.verts.size
        val gridN = if (onCard) onCardCount[GRID] else x.gridKey.size
        val staticN = if (onCard) onCardCount[STATIC] else x.staticKey.size
        val moversN = if (onCard) onCardCount[MOVERS] else x.movers.size
        oldN = if (onCard) onCardCount[OLD] else x.pairA.size
        // В цепочке тика ([resident]) залить заново с нужным местом нечем: место — с большим запасом (след клетки на оси
        // мира бывает в DDA_MAX ячеек), нехватка — ошибка тика ([overflow]).
        roomEntries = maxOf(if (resident) 2 * (gridN + 8 * verts) + 16 * DDA_MAX else 2 * (gridN + 4 * verts) + 1024, minEntries)
        roomStatic = maxOf(staticN + (if (resident) 8 else 4) * verts + 1024, minStatic)
        // Пар у вершины контура единицы (сцены касаний — до 2–4 в толпе): 16 на вершину — запас, а не 64 (на миллионе частиц
        // место под пары и касания — гигабайты карты).
        roomPairs = maxOf(if (resident) 4 * oldN + 16 * verts + 65536 else 2 * oldN + 48 * verts + 1024, minPairs)
        oldCap = if (resident) maxOf(oldN, roomPairs) else maxOf(1, oldN)
        val v1 = maxOf(1, verts)
        // Массивы — в пул заливки (UploadPool): нули — заливкой на самой карте, порядок указателей тот же.
        val p = ArrayList<Long>()
        fun keep(ptr: Long) = ptr.also { p.add(it) }
        fun f(a: FloatArray) = keep(pool.floats(a))
        fun i(a: IntArray) = keep(pool.ints(a))
        fun b(a: ByteArray) = keep(pool.bytes(a))
        // Только читают ядра (const в PairWorld) — сверкой с прошлой заливкой (кусок 26); заливка по кускам ([patch], 30.11:
        // выгрузка — exportContactPairsPatch, те же объекты) — только отрезки задетых частиц и их строк.
        fun cf(a: FloatArray, r: IndexRuns? = null) = keep(if (r != null) pool.constFloatsRuns(a, r) else pool.constFloats(a))
        fun ci(a: IntArray, r: IndexRuns? = null) = keep(if (r != null) pool.constIntsRuns(a, r) else pool.constInts(a))
        fun cb(a: ByteArray, r: IndexRuns? = null) = keep(if (r != null) pool.constBytesRuns(a, r) else pool.constBytes(a))
        val pP = patch?.particles; val pA = patch?.adjRecords; val pR = patch?.restRecords
        fun l(a: LongArray, room: Int) = keep(pool.longs(a, a.size, room))
        fun iz(count: Int) = keep(pool.zeros(4L * count))
        fun bz(count: Int) = keep(pool.zeros(count.toLong()))
        fun lz(count: Int) = keep(pool.zeros(8L * count))
        fun iRoom(a: IntArray, room: Int) = keep(pool.intsRoom(a, room))
        // Держит карта (кусок 30): слот с прежним содержимым — [live] элементов по [elem] байт из места [room].
        fun held(room: Int, live: Int, elem: Int) = keep(pool.keep(elem.toLong() * room, elem.toLong() * live))
        // Порядок — как поля PairWorld в pairs.cuh.
        if (onCard) { dBpX = held(n, n, 4); dBpY = held(n, n, 4); dBpSweep = held(n, n, 4) }
        else { dBpX = f(x.bpX); dBpY = f(x.bpY); dBpSweep = f(x.bpSweep) }
        bz(n); cf(x.contactRadius, pP)
        ci(x.verts); dVflag = iz(v1); dVstart = iz(v1)
        dMoverKey = if (onCard) held(v1, moversN, 8) else l(LongArray(x.movers.size) { x.movers[it].toLong() }, v1)
        dMoverAux = iz(v1)
        dMoverKey2 = lz(v1); dMoverAux2 = iz(v1); iz(v1)
        if (onCard) held(n, n, 1) else b(ByteArray(n).also { for (v in x.movers) it[v] = 1 })
        if (onCard) { dGKey = held(roomEntries, gridN, 8); dGV = held(roomEntries, gridN, 4) }
        else { dGKey = l(x.gridKey, roomEntries); dGV = iRoom(x.gridV, roomEntries) }
        dGKey2 = lz(roomEntries); dGV2 = iz(roomEntries); dGFlag = iz(roomEntries)
        dGStart = iz(roomEntries); dNCount = iz(v1); dNStart = iz(v1)
        dNKey = lz(roomEntries); dNV = iz(roomEntries); dNKey2 = lz(roomEntries)
        dNV2 = iz(roomEntries)
        if (onCard) { dSKey = held(roomStatic, staticN, 8); dSV = held(roomStatic, staticN, 4) }
        else { dSKey = l(x.staticKey, roomStatic); dSV = iRoom(x.staticV, roomStatic) }
        dSKey2 = lz(roomStatic)
        dSV2 = iz(roomStatic)
        if (onCard) { dOldA = held(oldCap, oldN, 4); dOldB = held(oldCap, oldN, 4) }
        else { dOldA = iRoom(x.pairA, oldCap); dOldB = iRoom(x.pairB, oldCap) }
        dPFlag = iz(oldCap); dPStart = iz(oldCap)
        lz(oldCap)
        dQNew = iz(v1); dQLow = iz(v1); dQNewStart = iz(v1); dQLowStart = iz(v1)
        lz(roomPairs); dLowKey = lz(roomPairs); dLowKey2 = lz(roomPairs)
        dZero = iz(roomPairs); dZero2 = iz(roomPairs); dPairA = iz(roomPairs); dPairB = iz(roomPairs)
        ci(x.adjStart, pP); ci(x.adjEnd, pP); ci(x.adj, pA); ci(x.cellGroup ?: IntArray(0), if (x.cellGroup != null) pP else null)
        ci(x.restStart, pP); ci(x.restOther, pR); cb(x.restTouch, pR)
        val count = IntArray(COUNTS)
        count[MOVERS] = moversN; count[GRID] = gridN; count[STATIC] = staticN; count[OLD] = oldN
        count[FULL] = x.full.i()
        dCount = i(count)
        // Сканы — по месту самого длинного сканируемого массива (вершины, записи сетки, старые пары), плитками по 4096.
        scanTiles = maxOf(1, (maxOf(v1, roomEntries, oldCap) + GSCAN_TILE - 1) / GSCAN_TILE)
        dScanPart = pool.take(4L * scanTiles) // не поле PairWorld: мимо списка указателей мира
        // Снимок состояния на начало тика (кусок 29) — тоже мимо списка указателей: привязки, подвижные, записи сеток, пары,
        // счётчики (место — как у самих массивов).
        snapX = pool.take(4L * n); snapY = pool.take(4L * n); snapSweep = pool.take(4L * n); snapMovers = pool.take(8L * v1)
        snapGKey = pool.take(8L * roomEntries); snapGV = pool.take(4L * roomEntries)
        snapSKey = pool.take(8L * roomStatic); snapSV = pool.take(4L * roomStatic)
        snapPairA = pool.take(4L * roomPairs); snapPairB = pool.take(4L * roomPairs); snapCount = pool.take(4L * COUNTS)
        val ints = intArrayOf(n, verts, (x.cellGroup != null).i(), x.restTouchOn.i(), roomEntries, roomStatic, roomPairs)
        val floats = floatArrayOf(x.cellSize, x.bpMargin)
        pool.flush()
        writeWorld(p, ints, floats)
        residentState = resident
        // Записи сеток у Kotlin — в порядке его хеш-таблиц; поиск на карте — двоичный, по упорядоченным. Свои у карты уже
        // упорядочены.
        if (onCard) return
        sort(dGKey, dGV, dGKey2, dGV2, GRID, roomEntries)
        sort(dSKey, dSV, dSKey2, dSV2, STATIC, roomStatic)
    }

    /** Последняя заливка — цепочкой тика ([upload] с resident): широкая фаза на карте живёт между тиками. */
    private var residentState = false

    private fun Boolean.i() = if (this) 1 else 0

    private var probed = false

    private fun writeWorld(pointers: List<Long>, ints: IntArray, floats: FloatArray) {
        val size = (8L * pointers.size + 4L * (ints.size + floats.size) + 7) / 8 * 8
        check(size == worldBytes) { "PairWorld: на карте $worldBytes байт, а у хоста $size — поля разошлись с pairs.cuh" }
        val buf = MemoryUtil.memCalloc(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        try {
            for (ptr in pointers) buf.putLong(ptr)
            for (v in ints) buf.putInt(v)
            for (v in floats) buf.putFloat(v)
            buf.flip()
            cu.upload(worldAddress, buf, size)
        } finally { MemoryUtil.memFree(buf) }
        if (probed) return
        val out = cu.alloc(8L * 7)
        try {
            MemoryStack.stackPush().use { stack -> cu.launch(probeKernel, 1, 1, 0, KernelArgs(stack, 1).ptr(out).done()) }
            val got = IntArray(14)
            cu.readInts(out, got)
            fun long(k: Int) = (got[2 * k].toLong() and 0xFFFFFFFFL) or (got[2 * k + 1].toLong() shl 32)
            val want = longArrayOf(pointers.first(), pointers.last(), ints.first().toLong(), ints.last().toLong(),
                floats.first().toRawBits().toLong(), floats.last().toRawBits().toLong(), worldBytes)
            for (k in want.indices) check(long(k) == want[k]) { "PairWorld: поле $k на карте ${long(k)}, у хоста ${want[k]}" }
        } finally { cu.free(out) }
        probed = true
    }

    private fun run(kernel: Long, threads: Int, build: (KernelArgs) -> KernelArgs = { it }, argc: Int = 0) {
        if (threads <= 0) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(kernel, (threads + THREADS - 1) / THREADS, THREADS, 0, build(KernelArgs(stack, argc)).done())
        }
    }

    /**
     * Запуск ядра, которое идёт шагом сетки до числа на карте (GRID_EACH, плитки по очереди): сетка по месту [room], но не
     * больше GRID_CAP блоков (кусок 21). Место на миллионе — миллионы записей при тысячах настоящих: запуск по нити на место
     * стоил ~20 мкс только на старт и выход пустых блоков, а таких запусков — сотни за тик.
     */
    private fun runEach(kernel: Long, room: Int, build: (KernelArgs) -> KernelArgs = { it }, argc: Int = 0) {
        if (room <= 0) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(kernel, minOf((room + THREADS - 1) / THREADS, CudaSubstep.GRID_CAP), THREADS, 0, build(KernelArgs(stack, argc)).done())
        }
    }

    /**
     * Поиск соседей (bp_query) — варп на перекладываемую клетку: блок CUDA из BPQ_WARPS варпов, клетки шагом сетки (не
     * больше BPQ_GRID блоков); [verts] — место (вершин контура), сколько клеток перекладывается — счётчик на карте.
     */
    private fun query(write: Int, verts: Int) {
        if (verts <= 0) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(queryKernel, minOf((verts + BPQ_WARPS - 1) / BPQ_WARPS, BPQ_GRID), BPQ_WARPS * 32, 0,
                KernelArgs(stack, 1).int(write).done())
        }
    }

    private fun countAt(k: Int) = dCount + 4L * k

    /**
     * Префиксная сумма [inp] → [out] (n — счётчик карты [countIdx] или [nConst]), итог — в счётчик [totalIdx]. Тремя
     * запусками по плиткам (gscan_*): одним блоком на весь массив (scan_ints) на мире в миллион это было 14.5 мс на тик.
     */
    private fun scan(inp: Long, out: Long, countIdx: Int, nConst: Int, totalIdx: Int) {
        val count = if (countIdx >= 0) countAt(countIdx) else 0L
        // Плитки — по очереди на ограниченной сетке (кусок 21): плиток по месту бывают тысячи при единицах настоящих.
        val grid = minOf(scanTiles, CudaSubstep.SCAN_GRID)
        MemoryStack.stackPush().use { stack ->
            cu.launch(gscanTilesKernel, grid, 1024, 0, KernelArgs(stack, 4).ptr(inp).ptr(count).int(nConst).ptr(dScanPart).done())
        }
        MemoryStack.stackPush().use { stack ->
            cu.launch(gscanPartialsKernel, 1, 1024, 0, KernelArgs(stack, 4).ptr(dScanPart).ptr(count).int(nConst).ptr(countAt(totalIdx)).done())
        }
        MemoryStack.stackPush().use { stack ->
            cu.launch(gscanApplyKernel, grid, 1024, 0, KernelArgs(stack, 5).ptr(inp).ptr(out).ptr(count).int(nConst).ptr(dScanPart).done())
        }
    }

    /** Проверка места между шагами обновления (bp_room): итог сверх места урезается, ставится BP_OVER и нужное место. */
    private fun room(phase: Int) = MemoryStack.stackPush().use { stack ->
        cu.launch(roomKernel, 1, 1, 0, KernelArgs(stack, 1).int(phase).done())
    }

    /** Упорядочить записи (ключ, номер) числом из счётчика [countIdx] на месте [room]: плитки, затем слияния уровнями. */
    private fun sort(key: Long, aux: Long, key2: Long, aux2: Long, countIdx: Int, room: Int) {
        if (room <= 0) return
        val cnt = countAt(countIdx)
        MemoryStack.stackPush().use { stack ->
            cu.launch(sortTilesKernel, minOf((room + SORT_TILE - 1) / SORT_TILE, CudaSubstep.GRID_CAP), THREADS, 0,
                KernelArgs(stack, 3).ptr(key).ptr(aux).ptr(cnt).done())
        }
        var sk = key; var sa = aux; var dk = key2; var da = aux2
        var width = SORT_TILE
        while (width < room) {
            val w = width
            val (a1, a2, b1, b2) = listOf(sk, sa, dk, da)
            runEach(sortMergeKernel, room, { it.ptr(a1).ptr(a2).ptr(b1).ptr(b2).ptr(cnt).int(w) }, 6)
            sk = b1; sa = b2; dk = a1; da = a2
            width *= 2
        }
        if (sk != key) {
            val (a1, a2) = sk to sa
            runEach(sortCopyKernel, room, { it.ptr(a1).ptr(a2).ptr(key).ptr(aux).ptr(cnt) }, 5)
        }
    }

    /** Повторов обновления с большим местом с создания (места не хватило — Kotlin растит массивы, карта заливает заново). */
    var regrows = 0; private set

    /**
     * Обновление списка пар (updateCandidates) над залитым [upload]: полная перестройка (неподвижная сетка — если залита
     * недействительной, подвижные — с нуля) или отсев уехавших; привязки, след в сетке, поиск соседей, уцелевшие пары,
     * слияние. Не хватило места (BP_OVER: итоги урезаны, обновление испорчено) — та же выгрузка заливается заново с нужным
     * местом и обновление повторяется: у Kotlin места сколько угодно (так бывает при пути клетки в DDA_MAX ячеек).
     */
    fun update() {
        val x = ex ?: error("широкая фаза не залита")
        repeat(MAX_REGROWS) {
            pass(x.full, x.staticRebuild, oldN)
            val c = IntArray(COUNTS); cu.readInts(dCount, c)
            if (c[OVER] == 0) return
            regrows++
            fun grow(room: Int, need: Int) = if (need > room) need + need / 4 + 1024 else room
            upload(x, grow(roomEntries, c[NEED_ENT]), grow(roomStatic, c[NEED_STATIC]), grow(roomPairs, c[NEED_PAIRS]))
        }
        error("широкая фаза: места не хватило и после $MAX_REGROWS заливок — ${roomReport()}")
    }

    // --- цепочка тика (кусок 7): широкая фаза живёт на карте между подшагами ---

    private var oldCap = 0
    private val setFullKernel = fn("bp_set_full")
    private val snapshotKernel = fn("bp_snapshot")
    private val restoreKernel = fn("bp_restore")
    private var snapX = 0L; private var snapY = 0L; private var snapSweep = 0L; private var snapMovers = 0L
    private var snapGKey = 0L; private var snapGV = 0L; private var snapSKey = 0L; private var snapSV = 0L
    private var snapPairA = 0L; private var snapPairB = 0L; private var snapCount = 0L
    /** Список пар между обновлениями (oldA/oldB, счётчик OLD): заливка кладёт сюда список Kotlin, bp_roll — новый. */
    private var dOldA = 0L; private var dOldB = 0L

    /**
     * Состояние широкой фазы на начало тика — в снимок (кусок 29, bp_snapshot): тик, который карта посчитала, а хост
     * отбросил, Kotlin считает от начала тика с этим состоянием, а не с полной перестройкой. Запуск — в графе тика.
     */
    fun snapshot() = MemoryStack.stackPush().use { stack ->
        val room = maxOf(n, roomEntries, roomStatic, roomPairs, 1)
        cu.launch(snapshotKernel, minOf((room + THREADS - 1) / THREADS, CudaSubstep.GRID_CAP), THREADS, 0,
            KernelArgs(stack, 11).ptr(snapX).ptr(snapY).ptr(snapSweep).ptr(snapMovers).ptr(snapGKey).ptr(snapGV)
                .ptr(snapSKey).ptr(snapSV).ptr(snapPairA).ptr(snapPairB).ptr(snapCount).done())
    }

    /**
     * Состояние на начало тика — обратно из снимка (кусок 30, bp_restore): тик с событием посреди тика карта считает заново
     * с начала, и широкая фаза начала тика остаётся на карте, а не едет через Kotlin туда и обратно. Звать до заливки
     * ([upload] с keep): та может выделить слоты снимка заново.
     */
    fun restoreSnapshot() {
        check(residentState) { "широкая фаза на карте не залита цепочкой тика" }
        MemoryStack.stackPush().use { stack ->
            val room = maxOf(n, roomEntries, roomStatic, roomPairs, 1)
            cu.launch(restoreKernel, minOf((room + THREADS - 1) / THREADS, CudaSubstep.GRID_CAP), THREADS, 0,
                KernelArgs(stack, 11).ptr(snapX).ptr(snapY).ptr(snapSweep).ptr(snapMovers).ptr(snapGKey).ptr(snapGV)
                    .ptr(snapSKey).ptr(snapSV).ptr(snapPairA).ptr(snapPairB).ptr(snapCount).done())
        }
    }

    /**
     * Состояние широкой фазы на карте — нынешнее или снимок на начало тика ([fromSnapshot]): то, что Kotlin держит после
     * обновления пар (BodyState.importDeviceBroadphase, кусок 29).
     */
    fun state(fromSnapshot: Boolean): io.github.some_example_name.physics.DeviceBroadphaseState {
        val c = IntArray(COUNTS); cu.readInts(if (fromSnapshot) snapCount else dCount, c)
        fun f(live: Long, snap: Long, count: Int) = FloatArray(count).also { if (count > 0) cu.readFloats(if (fromSnapshot) snap else live, it, count) }
        fun i(live: Long, snap: Long, count: Int) = IntArray(count).also { if (count > 0) cu.readInts(if (fromSnapshot) snap else live, it, count) }
        fun l(live: Long, snap: Long, count: Int) = LongArray(count).also { if (count > 0) cu.readLongs(if (fromSnapshot) snap else live, it, count) }
        val movers = l(dMoverKey, snapMovers, c[MOVERS])
        return io.github.some_example_name.physics.DeviceBroadphaseState(
            n = n, bpX = f(dBpX, snapX, n), bpY = f(dBpY, snapY, n), bpSweep = f(dBpSweep, snapSweep, n),
            movers = IntArray(movers.size) { movers[it].toInt() },
            gridKey = l(dGKey, snapGKey, c[GRID]), gridV = i(dGV, snapGV, c[GRID]),
            staticKey = l(dSKey, snapSKey, c[STATIC]), staticV = i(dSV, snapSV, c[STATIC]),
            pairA = i(dOldA, snapPairA, c[OLD]), pairB = i(dOldB, snapPairB, c[OLD]),
        )
    }

    /**
     * Обновление над тем, что уже на карте (залито [upload] с resident = true): [full] и [staticRebuild] — как решил бы
     * Kotlin (bpValid, staticValid); затем новый список пар становится старым (bp_roll). Хост ничего не читает: нехватку
     * места видно по [overflow] после тика. Признак полной перестройки ставит запуск (bp_set_full), а не запись хоста
     * посреди тика: так первый тик после заливки тоже идёт графом (кусок 25); [staticRebuild] решает только хост — какие
     * ядра запускать.
     */
    fun updateResident(full: Boolean, staticRebuild: Boolean) {
        MemoryStack.stackPush().use { stack -> cu.launch(setFullKernel, 1, 1, 0, KernelArgs(stack, 1).int(full.i()).done()) }
        pass(full, staticRebuild, oldCap)
        runEach(rollKernel, roomPairs)
    }

    /** Не хватило места в цепочке (итоги урезаны, тик испорчен) — читается раз в тик. */
    fun overflow(): Boolean { val c = IntArray(COUNTS); cu.readInts(dCount, c); return c[OVER] != 0 }

    /** Счётчики на карте (их читает [overflow]) — для сбора итога тика одним копированием. */
    internal val countsPtr: Long get() = dCount
    internal val countsBytes: Long get() = 4L * COUNTS

    /** Для касаний цепочки: список пар на карте, его число (адрес счётчика), место под пары, подвижные вершины. */
    internal val pairAPtr: Long get() = dPairA
    internal val pairBPtr: Long get() = dPairB
    internal val pairCountPtr: Long get() = countAt(PAIRS)
    internal val pairRoom: Int get() = roomPairs

    private fun pass(full: Boolean, staticRebuild: Boolean, oldLaunch: Int) {
        val v = verts
        run(beginKernel, v)
        if (full) {
            if (staticRebuild) {
                run(staticCountKernel, v)
                scan(dVflag, dVstart, -1, v, STATIC)
                room(0)
                run(staticWriteKernel, v)
                sort(dSKey, dSV, dSKey2, dSV2, STATIC, roomStatic)
            }
            run(beginKernel, v) // флаги подвижных (поиск неподвижной сетки их затёр)
            scan(dVflag, dVstart, -1, v, MOVERS)
            run(moversWriteKernel, v)
            sort(dMoverKey, dMoverAux, dMoverKey2, dMoverAux2, MOVERS, maxOf(1, v))
            run(movedAllKernel, maxOf(1, v))
        } else {
            run(movedFlagsKernel, v)
            scan(dVflag, dVstart, MOVERS, 0, MOVED)
            run(movedWriteKernel, v)
        }
        run(anchorKernel, v)
        scan(dNCount, dNStart, MOVED, 0, NEW_ENT)
        room(1)
        run(newEntriesKernel, v)
        sort(dNKey, dNV, dNKey2, dNV2, NEW_ENT, roomEntries)
        runEach(gridFlagsKernel, roomEntries)
        scan(dGFlag, dGStart, GRID, 0, GRID_KEPT)
        room(2)
        runEach(gridKeepKernel, roomEntries)
        runEach(merge2Kernel, roomEntries, {
            it.ptr(dGKey2).ptr(dGV2).ptr(countAt(GRID_KEPT)).ptr(dNKey).ptr(dNV).ptr(countAt(NEW_ENT))
                .ptr(dGKey).ptr(dGV).ptr(countAt(GRID))
        }, 9)
        query(0, v)
        scan(dQNew, dQNewStart, MOVED, 0, NEW)
        scan(dQLow, dQLowStart, MOVED, 0, LOW)
        room(3)
        query(1, v)
        sort(dLowKey, dZero, dLowKey2, dZero2, LOW, roomPairs)
        runEach(pairFlagsKernel, oldLaunch)
        scan(dPFlag, dPStart, OLD, 0, KEPT)
        runEach(pairKeepKernel, oldLaunch)
        room(4)
        runEach(mergeKernel, roomPairs)
    }

    /** Итог обновления на карте: список пар, привязки, подвижные вершины, записи обеих сеток (упорядочены по ключу). */
    class Result(
        val pairA: IntArray, val pairB: IntArray, val bpX: FloatArray, val bpY: FloatArray, val bpSweep: FloatArray,
        val movers: IntArray, val gridKey: LongArray, val gridV: IntArray, val staticKey: LongArray, val staticV: IntArray,
        /** Счётчики: уехавших, новых пар (партнёр больше, меньше), уцелевших. */
        val moved: Int, val newPairs: Int, val lowPairs: Int, val kept: Int,
    )

    fun result(): Result {
        val c = IntArray(COUNTS); cu.readInts(dCount, c)
        val pairs = c[PAIRS]
        val pa = IntArray(pairs); val pb = IntArray(pairs)
        if (pairs > 0) { cu.readInts(dPairA, pa, pairs); cu.readInts(dPairB, pb, pairs) }
        val bx = FloatArray(n); val by = FloatArray(n); val bs = FloatArray(n)
        if (n > 0) { cu.readFloats(dBpX, bx, n); cu.readFloats(dBpY, by, n); cu.readFloats(dBpSweep, bs, n) }
        val mk = LongArray(c[MOVERS]); cu.readLongs(dMoverKey, mk, mk.size)
        val gk = LongArray(c[GRID]); val gv = IntArray(c[GRID])
        if (gk.isNotEmpty()) { cu.readLongs(dGKey, gk, gk.size); cu.readInts(dGV, gv, gv.size) }
        val sk = LongArray(c[STATIC]); val sv = IntArray(c[STATIC])
        if (sk.isNotEmpty()) { cu.readLongs(dSKey, sk, sk.size); cu.readInts(dSV, sv, sv.size) }
        return Result(pa, pb, bx, by, bs, IntArray(mk.size) { mk[it].toInt() }, gk, gv, sk, sv, c[MOVED], c[NEW], c[LOW], c[KEPT])
    }

    /** Счётчики последнего обновления против мест под них — разбор флагов широкой фазы. */
    fun roomReport(): String {
        val c = IntArray(COUNTS); cu.readInts(dCount, c)
        return "записей подвижной сетки ${c[GRID]} (новых ${c[NEW_ENT]}) из $roomEntries, неподвижной ${c[STATIC]} из " +
            "$roomStatic, пар ${c[PAIRS]} (уцелевших ${c[KEPT]}, новых ${c[NEW]} + ${c[LOW]}) из $roomPairs, " +
            "партнёров у клетки до ${c[CAND_MAX]} из $CANDIDATES, уехавших ${c[MOVED]}, повторов с большим местом $regrows"
    }

    override fun close() { pool.free(); stage.free() }

    private companion object {
        const val THREADS = 256
        /** Варпов в блоке поиска соседей — BPQ_WARPS в pairs.cuh. */
        const val BPQ_WARPS = 8
        /** Наибольшая сетка поиска соседей (блоков): 16 тыс. варпов, дальше клетки шагом сетки. */
        const val BPQ_GRID = 2048
        const val SORT_TILE = 1024
        /** Плитка многоблочного скана — GSCAN_TILE в sort.cuh. */
        const val GSCAN_TILE = 4096
        // Счётчики карты — как BP_* в pairs.cuh.
        const val MOVERS = 0; const val MOVED = 1; const val GRID = 2; const val GRID_KEPT = 3; const val NEW_ENT = 4
        const val STATIC = 5; const val KEPT = 6; const val NEW = 7; const val LOW = 8; const val PAIRS = 9; const val OLD = 10
        const val CAND_MAX = 12; const val OVER = 13; const val NEED_ENT = 14; const val NEED_STATIC = 15; const val NEED_PAIRS = 16
        /** Признак полной перестройки следующего обновления — BP_FULL в pairs.cuh (ставит bp_set_full). */
        const val FULL = 20
        const val COUNTS = 24
        /** Партнёров у одной уехавшей клетки — BP_CAND в pairs.cuh. */
        const val CANDIDATES = 256
        /** Заливок с большим местом подряд, после которых обновление считается невозможным. */
        const val MAX_REGROWS = 4
        /** Самый длинный путь клетки в DDA (BoundaryContacts.DDA_MAX): запас места цепочки тика. */
        const val DDA_MAX = 4096
    }
}
