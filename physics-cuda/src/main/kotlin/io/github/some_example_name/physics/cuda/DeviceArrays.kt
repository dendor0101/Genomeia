package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.IndexRuns
import org.lwjgl.system.MemoryUtil

/**
 * Массивы на карте: выделить и залить из массива JVM, прочитать обратно. Перекладка — через временный буфер вне кучи:
 * драйвер читает и пишет только по адресу, а массивы JVM куча может двигать.
 */
internal fun CudaDriver.uploadFloats(a: FloatArray, count: Int = a.size): Long {
    val ptr = alloc(4L * count)
    val buf = MemoryUtil.memAlloc(4 * maxOf(1, count))
    try {
        buf.asFloatBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 4L * count)
    } finally { MemoryUtil.memFree(buf) }
    return ptr
}

internal fun CudaDriver.uploadInts(a: IntArray, count: Int = a.size): Long {
    val ptr = alloc(4L * count)
    val buf = MemoryUtil.memAlloc(4 * maxOf(1, count))
    try {
        buf.asIntBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 4L * count)
    } finally { MemoryUtil.memFree(buf) }
    return ptr
}

internal fun CudaDriver.uploadBytes(a: ByteArray, count: Int = a.size): Long {
    val ptr = alloc(count.toLong())
    val buf = MemoryUtil.memAlloc(maxOf(1, count))
    try {
        buf.put(a, 0, count).flip()
        if (count > 0) upload(ptr, buf, count.toLong())
    } finally { MemoryUtil.memFree(buf) }
    return ptr
}

internal fun CudaDriver.uploadDoubles(a: DoubleArray, count: Int = a.size): Long {
    val ptr = alloc(8L * count)
    val buf = MemoryUtil.memAlloc(8 * maxOf(1, count))
    try {
        buf.asDoubleBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 8L * count)
    } finally { MemoryUtil.memFree(buf) }
    return ptr
}

/**
 * Массивы карты, которые переливаются каждый тик (входы тика, липучки): место только растёт и между тиками не
 * освобождается. Выделить и освободить память карты на каждый массив каждый тик — десятки микросекунд на штуку, а
 * cuMemFree ещё и ждёт карту (замер 28.11: ~0.8 мс на тик у входов тика). Слот [k] — поле структуры по порядку.
 */
internal class ReusedDeviceArrays(private val cu: CudaDriver, slots: Int, private val stage: UploadStage) {
    private val ptr = LongArray(slots)
    private val room = LongArray(slots)

    /** Слот [k] не меньше [bytes] байт: тот же адрес, если места хватает. */
    private fun ensure(k: Int, bytes: Long): Long {
        if (ptr[k] == 0L || bytes > room[k]) {
            cu.free(ptr[k]); ptr[k] = 0L
            room[k] = maxOf(bytes, 64L, 2 * room[k]); ptr[k] = cu.alloc(room[k])
        }
        return ptr[k]
    }

    // Значения — в одну копию со всем входом тика (UploadStage, кусок 27): на карте они после stage.flush().
    fun floats(k: Int, a: FloatArray): Long = ensure(k, 4L * a.size).also { stage.floats(it, a) }
    fun ints(k: Int, a: IntArray): Long = ensure(k, 4L * a.size).also { stage.ints(it, a) }
    fun bytes(k: Int, a: ByteArray): Long = ensure(k, a.size.toLong()).also { stage.bytes(it, a) }

    fun free() { for (k in ptr.indices) { cu.free(ptr[k]); ptr[k] = 0L; room[k] = 0L } }
}

/**
 * Заливка одним копированием (кусок 26): отрезки (куда на карте, сколько байт) копятся в одном буфере хоста, а нули и
 * заполнители — одним описанием, без байт; [flush] — одна копия буфера на карту, одна — описаний, и ядро scatter_segments
 * раскладывает всё по местам. Прежде каждый массив заливки шёл своей копией, а каждый ноль — своей заливкой на карте: на
 * заливку мира игры сотни вызовов драйвера по десяткам микросекунд (копия 12.8 мс из 21 мс заливки, замер 28.11).
 * Длинный отрезок — кусками по [CHUNK]: ядро берёт блок на кусок. Байты на карте — те же, что у копий по одной.
 * Звать [flush] до любого запуска, который читает залитое (запуски идут после него в том же потоке по умолчанию).
 *
 * Буфер хоста — закреплённая память (CudaDriver.allocHost, кусок 27): из обычной памяти драйвер копирует через свой
 * промежуточный буфер, ~5.5 ГБ/с (1.5 мс на заливку мира игры в 8 МБ, замер 28.11). Массивы JVM пишутся в него сразу.
 */
internal class UploadStage(private val cu: CudaDriver, private val scatter: Long) {
    private var host: java.nio.ByteBuffer? = null
    private var used = 0
    private var dst = LongArray(1024); private var off = LongArray(1024); private var len = LongArray(1024)
    private var n = 0
    private var dev = 0L; private var devCap = 0L
    private var desc = 0L; private var descCap = 0
    private var descHost: java.nio.ByteBuffer? = null

    private fun seg(d: Long, o: Long, bytes: Long) {
        if (n == dst.size) { val c = 2 * n; dst = dst.copyOf(c); off = off.copyOf(c); len = len.copyOf(c) }
        dst[n] = d; off[n] = o; len[n] = bytes; n++
    }

    /** Место под [bytes] байт в буфере хоста, с выравниванием 16: адрес места (отрезок на карту [d] уже записан). */
    private fun place(d: Long, bytes: Long): Long {
        val at = (used + 15) and 15.inv()
        val end = at + bytes
        check(end < Int.MAX_VALUE) { "заливка больше 2 ГБ за раз" }
        val h = host
        if (h == null || end > h.capacity()) {
            val grown = cu.allocHost(maxOf(end, 2L * (h?.capacity() ?: 0), 1L shl 20))
            if (h != null) { MemoryUtil.memCopy(MemoryUtil.memAddress(h), MemoryUtil.memAddress(grown), used.toLong()); cu.freeHost(h) }
            host = grown
        }
        used = end.toInt()
        var k = 0L
        while (k < bytes) { val c = minOf(CHUNK, bytes - k); seg(d + k, at + k, c); k += c }
        return MemoryUtil.memAddress(host!!) + at
    }

    /** [bytes] байт хоста с адреса [src] — на карту по адресу [d]. */
    fun copy(d: Long, src: Long, bytes: Long) {
        if (bytes <= 0L) return
        MemoryUtil.memCopy(src, place(d, bytes), bytes)
    }

    // [count] значений массива JVM с [from] — на карту по адресу [d] (сразу в буфер копии; d — адрес значения from).
    fun floats(d: Long, a: FloatArray, from: Int = 0, count: Int = a.size - from) {
        if (count > 0) MemoryUtil.memFloatBuffer(place(d, 4L * count), count).put(a, from, count)
    }
    fun ints(d: Long, a: IntArray, from: Int = 0, count: Int = a.size - from) {
        if (count > 0) MemoryUtil.memIntBuffer(place(d, 4L * count), count).put(a, from, count)
    }
    fun bytes(d: Long, a: ByteArray, from: Int = 0, count: Int = a.size - from) {
        if (count > 0) MemoryUtil.memByteBuffer(place(d, count.toLong()), count).put(a, from, count)
    }
    fun doubles(d: Long, a: DoubleArray, from: Int = 0, count: Int = a.size - from) {
        if (count > 0) MemoryUtil.memDoubleBuffer(place(d, 8L * count), count).put(a, from, count)
    }
    fun longs(d: Long, a: LongArray, from: Int = 0, count: Int = a.size - from) {
        if (count > 0) MemoryUtil.memLongBuffer(place(d, 8L * count), count).put(a, from, count)
    }

    /**
     * [bytes] байт карты с [d] — 32-битным [pattern]. Нули и все единицы — с любого байта; иной заполнитель — только по
     * словам (место и длина кратны 4: слоты пула выровнены).
     */
    fun fill(d: Long, pattern: Int, bytes: Long) {
        if (bytes <= 0L) return
        require(pattern == 0 || pattern == -1 || ((d or bytes) and 3L) == 0L) { "заполнитель $pattern не по словам" }
        var k = 0L
        while (k < bytes) { val c = minOf(CHUNK, bytes - k); seg(d + k, SEG_FILL or (pattern.toLong() and 0xFFFFFFFFL), c); k += c }
    }

    /** Всё накопленное — на карту: копия буфера, копия описаний, раскладка ядром. */
    fun flush() {
        if (n == 0) return
        if (used > 0) {
            if (devCap < used) { cu.free(dev); devCap = maxOf(used.toLong(), 2 * devCap); dev = cu.alloc(devCap) }
            val h = host!!
            h.position(0); cu.upload(dev, h, used.toLong())
        }
        if (descCap < n) {
            cu.free(desc); descHost?.let { cu.freeHost(it) }
            descCap = maxOf(n, 2 * descCap); desc = cu.alloc(24L * descCap); descHost = cu.allocHost(24L * descCap)
        }
        val buf = descHost!!.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        for (k in 0 until n) buf.putLong(dst[k])
        for (k in 0 until n) buf.putLong(off[k])
        for (k in 0 until n) buf.putLong(len[k])
        buf.flip()
        cu.upload(desc, buf, 24L * n)
        org.lwjgl.system.MemoryStack.stackPush().use { stack ->
            cu.launch(scatter, minOf(n, 4096), 256, 0, KernelArgs(stack, 5).ptr(desc).ptr(desc + 8L * n).ptr(desc + 16L * n)
                .ptr(dev).int(n).done())
        }
        n = 0; used = 0
    }

    fun free() {
        cu.free(dev); dev = 0L; devCap = 0L; cu.free(desc); desc = 0L; descCap = 0
        host?.let { cu.freeHost(it) }; host = null; descHost?.let { cu.freeHost(it) }; descHost = null
    }

    private companion object {
        /** Кусок длинного отрезка: блок ядра раскладки на кусок (SEG_FILL — признак заполнителя, как в tick.cuh). */
        const val CHUNK = 256L * 1024L
        const val SEG_FILL = Long.MIN_VALUE
    }
}

/**
 * Память карты под заливку мира (кусок 17): k-й массив заливки берёт k-й слот (порядок массивов в заливке один и тот же),
 * и память не освобождается, если места хватает — растёт только. Освобождение памяти карты (cuMemFree) ждёт карту, а у миров
 * отбора, шагающих разом, — и чужие графы: заливка мира после события стоила 150–340 мс (1024 существа в 8 мирах, 28.11),
 * из них выгрузка у Kotlin ~45. Нули и заполнители ставятся на самой карте, а не копированием массивов с хоста (у касаний —
 * десятки массивов на всё место пар, 16 пар на вершину контура). Всё — через [stage] (кусок 26): одна копия на заливку.
 *
 * Массивы, которые ядра только читают (const в структурах мира на карте) и хост между заливками не пишет, заливаются
 * сверкой ([constFloats] и соседи, кусок 26): у слота есть копия хоста того, что на карте, и на карту идут только куски по
 * [PIECE] байт, которые сменились. Мир между заливками меняется по месту (разрыв, рождение, сон — единицы связей и
 * частиц), а заливался целиком. Байты на карте те же, что после заливки целиком: у такого слота карта и копия совпадают
 * (ядра его не пишут), а сменившееся место залито. Слот, который залит иначе (целиком, нулями) или выделен заново, копию
 * теряет — следующая сверка зальёт его целиком.
 */
internal class UploadPool(private val cu: CudaDriver, private val stage: UploadStage) {
    private var ptr = LongArray(64)
    private var room = LongArray(64)
    /** Сколько байт слот просил в последней заливке (место [room] — с запасом): длина, верная на карте у рабочей памяти. */
    private var used = LongArray(64)
    private var next = 0
    /**
     * Копия хоста содержимого слота на карте (только после заливки сверкой): у чисел int и байт — массив JVM того же вида
     * (сверка Arrays.mismatch), у float и double — их байты (сверка по байтам: биты и NaN — как есть; Arrays.mismatch у float
     * считает разные NaN одинаковыми). [shadowKind] — вид копии (SH_*), [shadowLen] — сколько её элементов (байт у SH_RAW)
     * верно, −1 — копии нет.
     */
    private var shadow = arrayOfNulls<Any>(64)
    private var shadowKind = IntArray(64)
    private var shadowLen = IntArray(64) { -1 }
    /** Буфер хоста под байты float и double (сверка по байтам); выделяется при первой такой заливке. */
    private var scratch: java.nio.ByteBuffer? = null

    /** Байт, залитых копией и сверенных без заливки (были те же), с начала — для отчёта о цене. */
    var copied = 0L; private set
    var skipped = 0L; private set

    /** Новая заливка: слоты снова с первого. */
    fun begin() { next = 0; midMissed = 0 }

    /**
     * ЗАЛИВКА ПОСРЕДИ ТИКА (вариант Б, CudaTick.midPatch): массивы, которые пишут ядра ([floatsRuns] и соседи), и рабочая
     * память карты ([zeros], [fill32], [intsRoom]) посреди тика верны на карте, а у Kotlin их числа — на начало тика. Такой
     * массив не заливается (отрезки runs не берутся): только хвост за прежней длиной, если массив вырос (организм разделился —
     * новый в конце), и отрезки force — их Kotlin поменял посреди тика сам (кольца мышц). Рабочая память не обнуляется, кроме
     * хвоста за прежним местом; выросший слот растёт копией на карте. Массивы, которые ядра только читают (const*), — как
     * всегда. Слот, в котором удержать нечего (его не было или в нём массив другого вида), заливается как обычно и
     * считается в [midMissed]: такой тик карта дальше не ведёт.
     */
    var midTick = false
    var midMissed = 0; private set

    /** Посреди тика: сколько элементов [a] на карте верно в следующем слоте (длина прежнего массива слота), или −1. */
    private fun midKept(a: Any): Int {
        val k = next
        if (k >= ptr.size || ptr[k] == 0L) return -1
        val w = written[k] ?: return -1
        if (w.javaClass != a.javaClass) return -1
        return minOf(lengthOf(w), lengthOf(a))
    }

    /**
     * Посреди тика: рабочая память — та же (мало места — прежнее копией на карте), хвост за прежней длиной — [value]. Прежняя
     * длина — сколько байт слот просил в прошлой заливке ([used]), а не его место: место с запасом в 1/8, и запас никто не
     * заливал. Рабочая память посреди тика растёт часто (организм отделился — суммы организмов и их пар, контур сменился —
     * рабочая память касаний, пробуждение — куски учёта импульса); до 30.11 хвост в пределах запаса оставался тем, что лежало
     * на карте. Сверка с отравленной памятью (CudaDriver.POISON) расхождений от этого не нашла — ядра эти места сначала
     * пишут, — но верна только длина, которую слот просил.
     */
    private fun midWork(bytes: Long, value: Int): Long {
        val k = next
        // Заполнитель 0 и −1 кладётся побайтно, иначе — словами (такие слоты и просят словами).
        val had = if (k < ptr.size && ptr[k] != 0L) minOf(used[k], bytes).let { if (value == 0 || value == -1) it else it / 4 * 4 } else 0L
        val p = slotKeep(bytes, had)
        if (bytes > had) stage.fill(p + had, value, bytes - had)
        written[next - 1] = null
        return lost(p)
    }

    /**
     * Слот с адресом [p] — без копии хоста: его содержимое на карте поменяли ядра так, как у хоста не будет (вариант Б: карта
     * погасила связи события, а Kotlin его не принял), и следующая заливка зальёт его целиком.
     */
    fun forget(p: Long) {
        if (p == 0L) return
        for (k in 0 until ptr.size) if (ptr[k] == p) { shadowLen[k] = -1; written[k] = null }
    }

    /** Залитое — на карту (UploadStage.flush). */
    fun flush() = stage.flush()

    /**
     * Следующий слот не меньше [bytes] байт (содержимое — прежнее; кто читает, тот заливает). Место — с запасом в 1/8: мир с
     * рождениями растёт по нескольку частиц, и без запаса почти каждая заливка выделяла бы массивы заново (у миллиона частиц
     * запас — около сотни мегабайт карты из 12 ГБ). Слот без заливки — рабочая память ядер: копии хоста у него больше нет.
     */
    fun take(bytes: Long): Long = lost(slot(bytes)).also { written[next - 1] = null }

    /** Следующий слот (как [take]); копия хоста остаётся, если слот не выделен заново (её сверяют const*). */
    private fun slot(bytes: Long): Long {
        if (next == ptr.size) {
            val c = 2 * next
            ptr = ptr.copyOf(c); room = room.copyOf(c); used = used.copyOf(c); shadow = shadow.copyOf(c); shadowKind = shadowKind.copyOf(c)
            shadowLen = shadowLen.copyOf(c).also { it.fill(-1, next, c) }
            written = written.copyOf(c)
        }
        val k = next++
        fresh = false
        used[k] = bytes
        if (ptr[k] == 0L || bytes > room[k]) {
            cu.free(ptr[k]); ptr[k] = 0L
            room[k] = maxOf(bytes + bytes / 8, 64L)
            ptr[k] = cu.alloc(room[k])
            shadowLen[k] = -1
            fresh = true
        }
        return ptr[k]
    }

    /**
     * ЗАЛИВКА ПО КУСКАМ (29.11): массив JVM, который слот получил в прошлой заливке, — по слоту. Тот же объект с теми же
     * числами, кроме отрезков, выгруженных заново, — на карту только они ([floatsRuns] и соседи). Слот выделен заново
     * ([fresh]) или массив другой — целиком.
     */
    private var written = arrayOfNulls<Any>(64)
    private var fresh = false

    private fun remember(a: Any) { written[next - 1] = a }

    /**
     * НОВОЕ ТЕЛО (29.11): массивы этой заливки, выросшие из массивов прошлой (новый → прежний; SubstepExport.grownFrom и
     * соседи у касаний, пластичности и сна). Прежняя часть такого массива на карте та же: заливаются отрезки и хвост, а мало
     * места — слот растёт копией на самой карте ([slotKeep]).
     */
    var grownFrom: java.util.IdentityHashMap<Any, Any>? = null

    /**
     * Сколько элементов [a] на карте уже верно в следующем (ещё не взятом) слоте: слот держит этот же массив — все, массив, из
     * которого [a] вырос, — его длину; иначе −1.
     */
    private fun keptLength(a: Any): Int {
        val k = next
        if (k >= ptr.size || ptr[k] == 0L) return -1
        val w = written[k] ?: return -1
        if (w === a) return lengthOf(a)
        return if (grownFrom?.get(a) === w) lengthOf(w) else -1
    }

    private fun lengthOf(a: Any): Int = when (a) {
        is FloatArray -> a.size; is IntArray -> a.size; is ByteArray -> a.size; is DoubleArray -> a.size; else -> -1
    }

    /**
     * Следующий слот не меньше [bytes] байт; первые [keep] байт (верные на карте) остаются и тогда, когда места мало и слот
     * выделяется заново, — копией на самой карте (как [keep] у широкой фазы).
     */
    private fun slotKeep(bytes: Long, keep: Long): Long {
        val k = next
        if (keep <= 0L || k >= ptr.size || ptr[k] == 0L || bytes <= room[k]) return slot(bytes)
        next++
        used[k] = bytes
        val r = maxOf(bytes + bytes / 8, 64L)
        val p = cu.alloc(r)
        cu.copy(p, ptr[k], minOf(keep, room[k]))
        cu.streamSync(0L) // копия идёт в потоке по умолчанию: прежний слот освобождается после неё
        cu.free(ptr[k])
        ptr[k] = p; room[k] = r
        shadowLen[k] = -1
        fresh = false
        return p
    }

    /**
     * Массив, который пишут ядра или хост: [runs] — выгруженные заново отрезки (null — весь массив заново). Тот же массив, что в
     * прошлой заливке, или выросший из него — на карту только отрезки и хвост за прежней длиной.
     */
    fun floatsRuns(a: FloatArray, runs: IndexRuns?, force: IndexRuns? = null): Long {
        if (midTick) {
            val mk = midKept(a)
            if (mk >= 0) {
                val p = slotKeep(4L * a.size, 4L * mk)
                force?.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.floats(p + 4L * from, a, from, to - from); copied += 4L * (to - from) } }
                if (a.size > mk) { stage.floats(p + 4L * mk, a, mk, a.size - mk); copied += 4L * (a.size - mk) }
                remember(a); return lost(p)
            }
            midMissed++
        }
        val kept = if (runs != null) keptLength(a) else -1
        val p = slotKeep(4L * a.size, if (kept > 0) 4L * kept else 0L)
        if (kept >= 0 && !fresh) {
            runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.floats(p + 4L * from, a, from, to - from); copied += 4L * (to - from) } }
            if (a.size > kept) { stage.floats(p + 4L * kept, a, kept, a.size - kept); copied += 4L * (a.size - kept) }
        } else { stage.floats(p, a); copied += 4L * a.size }
        remember(a); return lost(p)
    }
    fun intsRuns(a: IntArray, runs: IndexRuns?, force: IndexRuns? = null): Long {
        if (midTick) {
            val mk = midKept(a)
            if (mk >= 0) {
                val p = slotKeep(4L * a.size, 4L * mk)
                force?.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.ints(p + 4L * from, a, from, to - from); copied += 4L * (to - from) } }
                if (a.size > mk) { stage.ints(p + 4L * mk, a, mk, a.size - mk); copied += 4L * (a.size - mk) }
                remember(a); return lost(p)
            }
            midMissed++
        }
        val kept = if (runs != null) keptLength(a) else -1
        val p = slotKeep(4L * a.size, if (kept > 0) 4L * kept else 0L)
        if (kept >= 0 && !fresh) {
            runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.ints(p + 4L * from, a, from, to - from); copied += 4L * (to - from) } }
            if (a.size > kept) { stage.ints(p + 4L * kept, a, kept, a.size - kept); copied += 4L * (a.size - kept) }
        } else { stage.ints(p, a); copied += 4L * a.size }
        remember(a); return lost(p)
    }
    fun bytesRuns(a: ByteArray, runs: IndexRuns?, force: IndexRuns? = null): Long {
        if (midTick) {
            val mk = midKept(a)
            if (mk >= 0) {
                val p = slotKeep(a.size.toLong(), mk.toLong())
                force?.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.bytes(p + from, a, from, to - from); copied += (to - from).toLong() } }
                if (a.size > mk) { stage.bytes(p + mk, a, mk, a.size - mk); copied += (a.size - mk).toLong() }
                remember(a); return lost(p)
            }
            midMissed++
        }
        val kept = if (runs != null) keptLength(a) else -1
        val p = slotKeep(a.size.toLong(), if (kept > 0) kept.toLong() else 0L)
        if (kept >= 0 && !fresh) {
            runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.bytes(p + from, a, from, to - from); copied += (to - from).toLong() } }
            if (a.size > kept) { stage.bytes(p + kept, a, kept, a.size - kept); copied += (a.size - kept).toLong() }
        } else { stage.bytes(p, a); copied += a.size.toLong() }
        remember(a); return lost(p)
    }
    fun doublesRuns(a: DoubleArray, runs: IndexRuns?, force: IndexRuns? = null): Long {
        if (midTick) {
            val mk = midKept(a)
            if (mk >= 0) {
                val p = slotKeep(8L * a.size, 8L * mk)
                force?.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.doubles(p + 8L * from, a, from, to - from); copied += 8L * (to - from) } }
                if (a.size > mk) { stage.doubles(p + 8L * mk, a, mk, a.size - mk); copied += 8L * (a.size - mk) }
                remember(a); return lost(p)
            }
            midMissed++
        }
        val kept = if (runs != null) keptLength(a) else -1
        val p = slotKeep(8L * a.size, if (kept > 0) 8L * kept else 0L)
        if (kept >= 0 && !fresh) {
            runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) { stage.doubles(p + 8L * from, a, from, to - from); copied += 8L * (to - from) } }
            if (a.size > kept) { stage.doubles(p + 8L * kept, a, kept, a.size - kept); copied += 8L * (a.size - kept) }
        } else { stage.doubles(p, a); copied += 8L * a.size }
        remember(a); return lost(p)
    }

    /**
     * Массив, который ядра только читают: тот же объект (или выросший из него) — на карту и в копию хоста только [runs] и хвост
     * (остальное на карте и в копии то же), иначе — сверкой, как [constInts]. Копия хоста остаётся верной: сверке следующей
     * заливки целиком она нужна; не хватило её места (массив вырос) — её нет, следующая заливка целиком идёт без сверки.
     */
    fun constIntsRuns(a: IntArray, runs: IndexRuns?): Long {
        val kept = if (runs != null) peekKept(a, 4L * a.size) else -1
        if (kept < 0) return constInts(a).also { remember(a) }
        val p = slot(4L * a.size)
        val k = next - 1
        val s = shadow[k] as? IntArray
        val ok = s != null && shadowKind[k] == SH_INTS && shadowLen[k] == kept && s.size >= a.size
        fun put(from: Int, to: Int) {
            stage.ints(p + 4L * from, a, from, to - from); copied += 4L * (to - from)
            if (ok) System.arraycopy(a, from, s!!, from, to - from)
        }
        runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) put(from, to) }
        if (a.size > kept) put(kept, a.size)
        shadowLen[k] = if (ok) a.size else -1
        remember(a); return p
    }
    fun constBytesRuns(a: ByteArray, runs: IndexRuns?): Long {
        val kept = if (runs != null) peekKept(a, a.size.toLong()) else -1
        if (kept < 0) return constBytes(a).also { remember(a) }
        val p = slot(a.size.toLong())
        val k = next - 1
        val s = shadow[k] as? ByteArray
        val ok = s != null && shadowKind[k] == SH_BYTES && shadowLen[k] == kept && s.size >= a.size
        fun put(from: Int, to: Int) {
            stage.bytes(p + from, a, from, to - from); copied += (to - from).toLong()
            if (ok) System.arraycopy(a, from, s!!, from, to - from)
        }
        runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) put(from, to) }
        if (a.size > kept) put(kept, a.size)
        shadowLen[k] = if (ok) a.size else -1
        remember(a); return p
    }
    fun constFloatsRuns(a: FloatArray, runs: IndexRuns?): Long {
        val kept = if (runs != null) peekKept(a, 4L * a.size) else -1
        if (kept < 0) return constFloats(a).also { remember(a) }
        val p = slot(4L * a.size)
        val k = next - 1
        val s = shadow[k] as? java.nio.ByteBuffer
        val ok = s != null && shadowKind[k] == SH_RAW && shadowLen[k] == 4 * kept && s.capacity() >= 4 * a.size
        fun put(from: Int, to: Int) {
            stage.floats(p + 4L * from, a, from, to - from); copied += 4L * (to - from)
            if (ok) MemoryUtil.memFloatBuffer(MemoryUtil.memAddress(s!!) + 4L * from, to - from).put(a, from, to - from)
        }
        runs!!.forEach { from, end -> val to = minOf(end, a.size); if (to > from) put(from, to) }
        if (a.size > kept) put(kept, a.size)
        shadowLen[k] = if (ok) 4 * a.size else -1
        remember(a); return p
    }

    /**
     * Следующий слот (ещё не взятый) держит этот же массив или тот, из которого [a] вырос, и места ([bytes]) ему хватит без
     * нового выделения: сколько элементов [a] на карте верно; иначе −1.
     */
    private fun peekKept(a: Any, bytes: Long): Int {
        val kept = keptLength(a)
        return if (kept >= 0 && bytes <= room[next]) kept else -1
    }

    /** Слот только что взят и заливается не сверкой (или его пишут ядра) — копии хоста больше нет. */
    private fun lost(p: Long): Long { shadowLen[next - 1] = -1; return p }

    /**
     * Следующий слот не меньше [bytes] байт, содержимое которого карта держит между заливками (широкая фаза, кусок 30):
     * первые [live] байт остаются и тогда, когда места мало и слот выделяется заново, — копией на самой карте. Слоту не с
     * чего остаться (его ещё не было) — ошибка: держать на карте нечего.
     */
    fun keep(bytes: Long, live: Long): Long {
        val k = next
        check(k < ptr.size && ptr[k] != 0L) { "слот $k пула ни разу не заливался: держать на карте нечего" }
        next++
        used[k] = bytes
        if (bytes > room[k]) {
            val r = maxOf(bytes + bytes / 8, 64L)
            val p = cu.alloc(r)
            cu.copy(p, ptr[k], minOf(live, room[k]))
            cu.streamSync(0L) // копия идёт в потоке по умолчанию: прежний слот освобождается после неё
            cu.free(ptr[k])
            ptr[k] = p; room[k] = r
        }
        shadowLen[k] = -1
        return ptr[k]
    }

    // Целиком: массив, который пишут ядра (или хост между заливками) — сразу в буфер копии.
    fun floats(a: FloatArray): Long = take(4L * a.size).also { stage.floats(it, a); copied += 4L * a.size; remember(a) }
    fun ints(a: IntArray): Long = take(4L * a.size).also { stage.ints(it, a); copied += 4L * a.size; remember(a) }
    fun bytes(a: ByteArray): Long = take(a.size.toLong()).also { stage.bytes(it, a); copied += a.size; remember(a) }
    fun doubles(a: DoubleArray): Long = take(8L * a.size).also { stage.doubles(it, a); copied += 8L * a.size; remember(a) }

    // Сверкой: массив, который ядра только читают (const в структурах на карте) и хост между заливками не пишет.
    fun constInts(a: IntArray): Long {
        val p = slot(4L * a.size)
        val s = typedShadow(SH_INTS, a.size, { IntArray(it) }, { o, n -> (o as IntArray).copyOf(n) }, { (it as IntArray).size }) as IntArray
        remember(a)
        diff(p, a.size, 4, SH_INTS,
            { at, end -> java.util.Arrays.mismatch(a, at, end, s, at, end) },
            { from, to -> stage.ints(p + 4L * from, a, from, to - from); System.arraycopy(a, from, s, from, to - from) })
        return p
    }
    fun constBytes(a: ByteArray): Long {
        val p = slot(a.size.toLong())
        val s = typedShadow(SH_BYTES, a.size, { ByteArray(it) }, { o, n -> (o as ByteArray).copyOf(n) }, { (it as ByteArray).size }) as ByteArray
        remember(a)
        diff(p, a.size, 1, SH_BYTES,
            { at, end -> java.util.Arrays.mismatch(a, at, end, s, at, end) },
            { from, to -> stage.bytes(p + from, a, from, to - from); System.arraycopy(a, from, s, from, to - from) })
        return p
    }
    fun constFloats(a: FloatArray): Long {
        val p = slot(4L * a.size)
        if (a.isNotEmpty()) MemoryUtil.memFloatBuffer(scratchFor(4L * a.size), a.size).put(a, 0, a.size)
        remember(a)
        rawDiff(p, 4 * a.size)
        return p
    }
    fun constDoubles(a: DoubleArray): Long {
        val p = slot(8L * a.size)
        if (a.isNotEmpty()) MemoryUtil.memDoubleBuffer(scratchFor(8L * a.size), a.size).put(a, 0, a.size)
        remember(a)
        rawDiff(p, 8 * a.size)
        return p
    }

    /** Копия слота вида [kind] не меньше [n] элементов (верное начало прежней — сохраняется); другой вид — копии нет. */
    private inline fun typedShadow(kind: Int, n: Int, make: (Int) -> Any, grow: (Any, Int) -> Any, size: (Any) -> Int): Any {
        val k = next - 1
        val old = shadow[k]
        // Слот в этой заливке — другого вида, чем в прошлой (у касаний набор массивов зависит от режима): копии нет.
        if (shadowKind[k] != kind || old == null) {
            (old as? java.nio.ByteBuffer)?.let { MemoryUtil.memFree(it) }
            shadowLen[k] = -1; shadowKind[k] = kind; return make(maxOf(n, 16)).also { shadow[k] = it }
        }
        if (size(old) < n) return grow(old, maxOf(n, size(old) + size(old) / 8)).also { shadow[k] = it }
        return old
    }

    /**
     * Сверка [n] элементов по [elem] байт с копией слота (последнего взятого, адрес на карте [p]): [firstDiff] (at, end) —
     * первое отличие на [at, end) от at или −1; [put] (from, to) — на карту и в копию. Сменившиеся куски по [PIECE] байт
     * подряд — одним отрезком.
     */
    private inline fun diff(p: Long, n: Int, elem: Int, kind: Int, firstDiff: (Int, Int) -> Int, put: (Int, Int) -> Unit) {
        val k = next - 1
        val known = if (shadowKind[k] == kind) shadowLen[k] else -1
        if (known < 0) { put(0, n); copied += elem.toLong() * n; shadowLen[k] = n; return }
        val piece = (PIECE / elem).toInt()
        val common = minOf(known, n)
        var at = 0 // всегда на границе куска (или в конце общей части)
        while (at < common) {
            // Первое отличие от at — одним сравнением до конца общей части (у почти всех массивов его нет вовсе).
            val d = firstDiff(at, common)
            if (d < 0) { skipped += elem.toLong() * (common - at); break }
            val start = (at + d) / piece * piece
            skipped += elem.toLong() * (start - at)
            var end = minOf(start + piece, common)
            while (end < common) {
                val c = minOf(piece, common - end)
                if (firstDiff(end, end + c) < 0) break
                end += c
            }
            put(start, end); copied += elem.toLong() * (end - start)
            at = end
        }
        if (n > common) { put(common, n); copied += elem.toLong() * (n - common) }
        shadowLen[k] = n
    }

    /** Сверка байт массива в [scratch] ([bytes] байт) с байтовой копией слота (float и double — биты как есть). */
    private fun rawDiff(p: Long, bytes: Int) {
        val k = next - 1
        // Слот в прошлой заливке был другого вида (массив int или байт JVM): копии нет.
        if (shadowKind[k] != SH_RAW) { shadowLen[k] = -1; shadowKind[k] = SH_RAW; if (shadow[k] !is java.nio.ByteBuffer) shadow[k] = null }
        var sh = shadow[k] as java.nio.ByteBuffer?
        if (sh == null || sh.capacity() < bytes) {
            val grown = MemoryUtil.memAlloc(maxOf(bytes, room[k].toInt(), 16))
            if (sh != null) { if (shadowLen[k] > 0) MemoryUtil.memCopy(MemoryUtil.memAddress(sh), MemoryUtil.memAddress(grown), shadowLen[k].toLong()); MemoryUtil.memFree(sh) }
            sh = grown; shadow[k] = grown
        }
        val src = if (bytes > 0) MemoryUtil.memAddress(scratch!!) else 0L
        val dst = MemoryUtil.memAddress(sh)
        diff(p, bytes, 1, SH_RAW,
            { at, end -> MemoryUtil.memByteBuffer(src + at, end - at).mismatch(MemoryUtil.memByteBuffer(dst + at, end - at)) },
            { from, to -> stage.copy(p + from, src + from, (to - from).toLong()); MemoryUtil.memCopy(src + from, dst + from, (to - from).toLong()) })
    }

    private fun scratchFor(bytes: Long): Long {
        val s = scratch
        if (s == null || bytes > s.capacity()) {
            if (s != null) MemoryUtil.memFree(s)
            scratch = MemoryUtil.memAlloc(maxOf(bytes.toInt(), 2 * (s?.capacity() ?: 0), 1 shl 16))
        }
        return MemoryUtil.memAddress(scratch!!)
    }

    /** [count] 64-битных ключей [a] и нули до места [roomCount] (как uploadLongs). */
    fun longs(a: LongArray, count: Int, roomCount: Int): Long {
        val total = maxOf(roomCount, count)
        return take(8L * total).also {
            stage.longs(it, a, 0, count); copied += 8L * count
            if (total > count) stage.fill(it + 8L * count, 0, 8L * (total - count))
        }
    }

    /** [roomCount] 32-битных чисел: начало [a] и нули до места (как uploadInts(a.copyOf(roomCount))). */
    fun intsRoom(a: IntArray, roomCount: Int): Long {
        if (midTick) return midWork(4L * roomCount, 0)
        val count = minOf(a.size, roomCount)
        return take(4L * roomCount).also {
            stage.ints(it, a, 0, count); copied += 4L * count
            if (roomCount > count) stage.fill(it + 4L * count, 0, 4L * (roomCount - count))
        }
    }

    /** [bytes] байт нулей (посреди тика — рабочая память как есть, [midTick]). */
    fun zeros(bytes: Long): Long = if (midTick) midWork(bytes, 0) else take(bytes).also { stage.fill(it, 0, bytes) }

    /** [count] 32-битных слов со значением [value] (посреди тика — рабочая память как есть, [midTick]). */
    fun fill32(count: Int, value: Int): Long =
        if (midTick) midWork(4L * count, value) else take(4L * count).also { stage.fill(it, value, 4L * count) }

    fun free() {
        for (k in ptr.indices) { cu.free(ptr[k]); (shadow[k] as? java.nio.ByteBuffer)?.let { MemoryUtil.memFree(it) } }
        ptr.fill(0L); room.fill(0L); used.fill(0L); written.fill(null); shadow.fill(null); shadowKind.fill(0); shadowLen.fill(-1); next = 0
        scratch?.let { MemoryUtil.memFree(it) }; scratch = null
    }

    private companion object {
        /** Кусок сверки: сменившийся кусок заливается целиком (мелкий — сравнение дороже копии, крупный — лишние байты). */
        const val PIECE = 4096L
        // Вид копии слота.
        const val SH_INTS = 1
        const val SH_BYTES = 2
        const val SH_RAW = 3
    }
}

/** Шаг FNV-1a по 64-битному значению (отпечатки запусков и аргументов ядер, кусок 25). */
internal fun fnvMix(h: Long, v: Long): Long {
    var x = h
    for (s in 0 until 64 step 8) x = (x xor ((v ushr s) and 0xFF)) * 0x100000001b3L
    return x
}

/** Перезаписать уже выделенный массив карты [ptr] первыми [count] значениями [a]. */
internal fun CudaDriver.writeDoubles(ptr: Long, a: DoubleArray, count: Int = a.size) {
    val buf = MemoryUtil.memAlloc(8 * maxOf(1, count))
    try {
        buf.asDoubleBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 8L * count)
    } finally { MemoryUtil.memFree(buf) }
}

/** Перезаписать уже выделенный массив карты [ptr] первыми [count] ключами [a]. */
internal fun CudaDriver.writeLongs(ptr: Long, a: LongArray, count: Int = a.size) {
    val buf = MemoryUtil.memAlloc(8 * maxOf(1, count))
    try {
        buf.asLongBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 8L * count)
    } finally { MemoryUtil.memFree(buf) }
}

/** 64-битные ключи (ячейки, пары широкой фазы): [room] — место на карте не меньше [count] (остаток — нули). */
internal fun CudaDriver.uploadLongs(a: LongArray, count: Int = a.size, room: Int = count): Long {
    val ptr = alloc(8L * maxOf(room, count))
    val buf = MemoryUtil.memCalloc(8 * maxOf(1, room, count))
    try {
        buf.asLongBuffer().put(a, 0, count)
        if (maxOf(room, count) > 0) upload(ptr, buf, 8L * maxOf(room, count))
    } finally { MemoryUtil.memFree(buf) }
    return ptr
}

internal fun CudaDriver.readLongs(ptr: Long, out: LongArray, count: Int = out.size) {
    val buf = MemoryUtil.memAlloc(8 * maxOf(1, count))
    try {
        if (count > 0) download(buf, ptr, 8L * count)
        buf.asLongBuffer().get(out, 0, count)
    } finally { MemoryUtil.memFree(buf) }
}

/** Перезаписать уже выделенный массив карты [ptr] первыми [count] значениями [a]. */
internal fun CudaDriver.writeInts(ptr: Long, a: IntArray, count: Int = a.size) {
    val buf = MemoryUtil.memAlloc(4 * maxOf(1, count))
    try {
        buf.asIntBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 4L * count)
    } finally { MemoryUtil.memFree(buf) }
}

internal fun CudaDriver.readDoubles(ptr: Long, out: DoubleArray, count: Int = out.size) {
    val buf = MemoryUtil.memAlloc(8 * maxOf(1, count))
    try {
        download(buf, ptr, 8L * count)
        buf.asDoubleBuffer().get(out, 0, count)
    } finally { MemoryUtil.memFree(buf) }
}

/** Перезаписать уже выделенный массив карты [ptr] первыми [count] байтами [a]. */
internal fun CudaDriver.writeBytes(ptr: Long, a: ByteArray, count: Int = a.size) {
    val buf = MemoryUtil.memAlloc(maxOf(1, count))
    try {
        buf.put(a, 0, count).flip()
        if (count > 0) upload(ptr, buf, count.toLong())
    } finally { MemoryUtil.memFree(buf) }
}

/** Перезаписать уже выделенный массив карты [ptr] первыми [count] значениями [a]. */
internal fun CudaDriver.writeFloats(ptr: Long, a: FloatArray, count: Int = a.size) {
    val buf = MemoryUtil.memAlloc(4 * maxOf(1, count))
    try {
        buf.asFloatBuffer().put(a, 0, count)
        if (count > 0) upload(ptr, buf, 4L * count)
    } finally { MemoryUtil.memFree(buf) }
}

internal fun CudaDriver.readFloats(ptr: Long, out: FloatArray, count: Int = out.size) {
    val buf = MemoryUtil.memAlloc(4 * maxOf(1, count))
    try {
        download(buf, ptr, 4L * count)
        buf.asFloatBuffer().get(out, 0, count)
    } finally { MemoryUtil.memFree(buf) }
}

/** [count] чисел float с карты [ptr] — в [out] с места [at]. */
internal fun CudaDriver.readFloatsAt(ptr: Long, out: FloatArray, at: Int, count: Int) {
    if (count <= 0) return
    val buf = MemoryUtil.memAlloc(4 * count)
    try {
        download(buf, ptr, 4L * count)
        buf.asFloatBuffer().get(out, at, count)
    } finally { MemoryUtil.memFree(buf) }
}

internal fun CudaDriver.readInts(ptr: Long, out: IntArray, count: Int = out.size) {
    val buf = MemoryUtil.memAlloc(4 * maxOf(1, count))
    try {
        download(buf, ptr, 4L * count)
        buf.asIntBuffer().get(out, 0, count)
    } finally { MemoryUtil.memFree(buf) }
}

/** Биты одинаковы, или оба значения — NaN (у карты NaN свой, 0x7FFFFFFF; у x86 — 0xFFC00000: это не расхождение закона). */
internal fun sameBits(a: Float, b: Float): Boolean =
    a.toRawBits() == b.toRawBits() || (a.isNaN() && b.isNaN())
