package io.github.some_example_name.physics.cuda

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
internal class ReusedDeviceArrays(private val cu: CudaDriver, slots: Int) {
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

    fun floats(k: Int, a: FloatArray): Long = ensure(k, 4L * a.size).also { cu.writeFloats(it, a) }
    fun ints(k: Int, a: IntArray): Long = ensure(k, 4L * a.size).also { cu.writeInts(it, a) }
    fun bytes(k: Int, a: ByteArray): Long = ensure(k, a.size.toLong()).also { cu.writeBytes(it, a) }

    fun free() { for (k in ptr.indices) { cu.free(ptr[k]); ptr[k] = 0L; room[k] = 0L } }
}

/**
 * Память карты под заливку мира (кусок 17): k-й массив заливки берёт k-й слот (порядок массивов в заливке один и тот же),
 * и память не освобождается, если места хватает — растёт только. Освобождение памяти карты (cuMemFree) ждёт карту, а у миров
 * отбора, шагающих разом, — и чужие графы: заливка мира после события стоила 150–340 мс (1024 существа в 8 мирах, 28.11),
 * из них выгрузка у Kotlin ~45. Нули и заполнители ставятся на самой карте (cuMemsetD8/D32), а не копированием массивов с
 * хоста (у касаний — десятки массивов на всё место пар, 16 пар на вершину контура). Байты на карте те же.
 */
internal class UploadPool(private val cu: CudaDriver) {
    private var ptr = LongArray(64)
    private var room = LongArray(64)
    private var next = 0

    /** Новая заливка: слоты снова с первого. */
    fun begin() { next = 0 }

    /**
     * Следующий слот не меньше [bytes] байт (содержимое — прежнее; кто читает, тот заливает). Место — с запасом в 1/8: мир с
     * рождениями растёт по нескольку частиц, и без запаса почти каждая заливка выделяла бы массивы заново (у миллиона частиц
     * запас — около сотни мегабайт карты из 12 ГБ).
     */
    fun take(bytes: Long): Long {
        if (next == ptr.size) { ptr = ptr.copyOf(2 * next); room = room.copyOf(2 * next) }
        val k = next++
        if (ptr[k] == 0L || bytes > room[k]) {
            cu.free(ptr[k]); ptr[k] = 0L
            room[k] = maxOf(bytes + bytes / 8, 64L)
            ptr[k] = cu.alloc(room[k])
        }
        return ptr[k]
    }

    fun floats(a: FloatArray): Long = take(4L * a.size).also { if (a.isNotEmpty()) cu.writeFloats(it, a) }
    fun ints(a: IntArray): Long = take(4L * a.size).also { if (a.isNotEmpty()) cu.writeInts(it, a) }
    fun bytes(a: ByteArray): Long = take(a.size.toLong()).also { if (a.isNotEmpty()) cu.writeBytes(it, a) }
    fun doubles(a: DoubleArray): Long = take(8L * a.size).also { if (a.isNotEmpty()) cu.writeDoubles(it, a) }

    /** [count] 64-битных ключей [a] и нули до места [roomCount] (как uploadLongs). */
    fun longs(a: LongArray, count: Int, roomCount: Int): Long {
        val total = maxOf(roomCount, count)
        return take(8L * total).also {
            if (count > 0) cu.writeLongs(it, a, count)
            if (total > count) cu.memsetD8(it + 8L * count, 0, 8L * (total - count))
        }
    }

    /** [roomCount] 32-битных чисел: начало [a] и нули до места (как uploadInts(a.copyOf(roomCount))). */
    fun intsRoom(a: IntArray, roomCount: Int): Long {
        val count = minOf(a.size, roomCount)
        return take(4L * roomCount).also {
            if (count > 0) cu.writeInts(it, a, count)
            if (roomCount > count) cu.memsetD8(it + 4L * count, 0, 4L * (roomCount - count))
        }
    }

    /** [bytes] байт нулей. */
    fun zeros(bytes: Long): Long = take(bytes).also { cu.memsetD8(it, 0, bytes) }

    /** [count] 32-битных слов со значением [value]. */
    fun fill32(count: Int, value: Int): Long = take(4L * count).also { cu.memsetD32(it, value, count.toLong()) }

    fun free() { for (k in ptr.indices) cu.free(ptr[k]); ptr.fill(0L); room.fill(0L); next = 0 }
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
