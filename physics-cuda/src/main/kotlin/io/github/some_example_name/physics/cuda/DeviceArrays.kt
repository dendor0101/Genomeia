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
