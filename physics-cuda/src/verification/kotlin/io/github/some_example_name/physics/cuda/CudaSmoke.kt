package io.github.some_example_name.physics.cuda

import org.lwjgl.system.MemoryStack
import java.util.Locale
import java.util.Random
import kotlin.math.sqrt

/**
 * ПРОВЕРКА ЭТАПА 0 (26.11.2026, docs/CUDA_PORT.md): карта и драйвер, загрузка PTX, запуск ядра, таймеры — и арифметика карты
 * против JVM бит в бит. Тулкит не нужен: ядра — ручной PTX (resources/cuda/smoke.ptx), драйвер переводит его под карту.
 *
 * Арифметика — главный вопрос всего опыта: закон физики считается умножением, сложением, корнем и делением float, и если
 * карта округляет их не так, как JVM, побитового совпадения не будет ни у одного ядра. Здесь каждая операция — на 4 млн
 * пар: половина — случайные битовые узоры (нули, денормали, бесконечности, NaN, огромные и крошечные числа), половина —
 * обычные значения мира (±10). Сверка — побитово; NaN с NaN считаются равными (у карты свой узор NaN, 0x7FFFFFFF, у x86 —
 * 0xFFC00000; в мире NaN не бывает — это уже авария, «числа конечны»).
 *
 * gradlew --no-daemon :physics-cuda:cudaSmoke
 */
fun main() {
    Locale.setDefault(Locale.ROOT)
    CudaDriver.open().use { cu ->
        val v = cu.driverVersion
        println("CUDA: драйвер ${v / 1000}.${v % 1000 / 10}, устройств ${cu.deviceCount}")
        val dev = cu.device(0)
        val major = cu.attribute(CudaDriver.CU_DEVICE_ATTRIBUTE_COMPUTE_CAPABILITY_MAJOR, dev)
        val minor = cu.attribute(CudaDriver.CU_DEVICE_ATTRIBUTE_COMPUTE_CAPABILITY_MINOR, dev)
        val sms = cu.attribute(CudaDriver.CU_DEVICE_ATTRIBUTE_MULTIPROCESSOR_COUNT, dev)
        val timeout = cu.attribute(CudaDriver.CU_DEVICE_ATTRIBUTE_KERNEL_EXEC_TIMEOUT, dev)
        println("CUDA: карта «${cu.deviceName(dev)}», вычислительная версия $major.$minor, SM $sms, " +
            "память ${cu.totalMemory(dev) / (1 shl 20)} МБ, сторожевой таймер Windows ${if (timeout != 0) "есть" else "нет"}")
        cu.usePrimaryContext(dev)
        val ptx = CudaDriver::class.java.getResource("/cuda/smoke.ptx")!!.readText()
        val module = cu.loadPtx(ptx)
        try {
            addOne(cu, cu.function(module, "add_one"))
            ieeeOps(cu, cu.function(module, "ieee_ops"))
        } finally { cu.unload(module) }
    }
}

private fun addOne(cu: CudaDriver, f: Long) {
    val n = 1 shl 20
    val a = FloatArray(n) { it * 0.25f - 1000f }
    val d = cu.uploadFloats(a)
    try {
        val start = cu.event(); val end = cu.event()
        MemoryStack.stackPush().use { stack ->
            val args = KernelArgs(stack, 2).ptr(d).int(n).done()
            cu.record(start)
            cu.launch(f, (n + 255) / 256, 256, 0, args)
            cu.record(end); cu.waitEvent(end)
        }
        val ms = cu.elapsedMs(start, end)
        cu.destroyEvent(start); cu.destroyEvent(end)
        val out = FloatArray(n)
        cu.readFloats(d, out)
        var bad = 0
        for (i in 0 until n) if (!sameBits(out[i], a[i] + 1.0f)) bad++
        println("add_one: ${if (bad == 0) "ok" else "РАСХОЖДЕНИЙ $bad"} на $n числах, ядро %.3f мс".format(ms))
    } finally { cu.free(d) }
}

private fun ieeeOps(cu: CudaDriver, f: Long) {
    val n = 1 shl 22
    val rnd = Random(20261126L)
    val a = FloatArray(n); val b = FloatArray(n); val c = FloatArray(n)
    // Особые значения — первыми, во всех сочетаниях друг с другом.
    val special = floatArrayOf(0.0f, -0.0f, 1.0f, -1.0f, Float.MIN_VALUE, -Float.MIN_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE,
        Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN, java.lang.Float.MIN_NORMAL, 1e-38f, 3e-39f, 1e-12f, 0.6f)
    var k = 0
    for (x in special) for (y in special) for (z in special) { a[k] = x; b[k] = y; c[k] = z; k++ }
    for (i in k until n) {
        if (i % 2 == 0) {
            a[i] = Float.fromBits(rnd.nextInt()); b[i] = Float.fromBits(rnd.nextInt()); c[i] = Float.fromBits(rnd.nextInt())
        } else {
            a[i] = (rnd.nextFloat() - 0.5f) * 20f; b[i] = (rnd.nextFloat() - 0.5f) * 20f; c[i] = (rnd.nextFloat() - 0.5f) * 20f
        }
    }
    val da = cu.uploadFloats(a); val db = cu.uploadFloats(b); val dc = cu.uploadFloats(c)
    val dout = cu.alloc(16L * n)
    try {
        MemoryStack.stackPush().use { stack ->
            val args = KernelArgs(stack, 5).ptr(da).ptr(db).ptr(dc).ptr(dout).int(n).done()
            cu.launch(f, (n + 255) / 256, 256, 0, args)
            cu.synchronize()
        }
        val out = FloatArray(4 * n)
        cu.readFloats(dout, out)
        val names = arrayOf("a*b", "a*b+c", "sqrt(a)", "b/a")
        val bad = IntArray(4); val nanBits = IntArray(4); val firstBad = IntArray(4) { -1 }
        for (i in 0 until n) {
            val p = a[i] * b[i]
            val expect = floatArrayOf(p, p + c[i], sqrt(a[i]), b[i] / a[i])
            for (q in 0..3) {
                val g = out[4 * i + q]; val e = expect[q]
                if (g.toRawBits() == e.toRawBits()) continue
                if (g.isNaN() && e.isNaN()) { nanBits[q]++; continue }
                bad[q]++; if (firstBad[q] < 0) firstBad[q] = i
            }
        }
        for (q in 0..3) {
            val first = firstBad[q]
            val detail = if (first < 0) "" else " — первое: a=%s b=%s c=%s карта=%08x JVM=%08x".format(
                a[first], b[first], c[first], out[4 * first + q].toRawBits(),
                floatArrayOf(a[first] * b[first], a[first] * b[first] + c[first], sqrt(a[first]), b[first] / a[first])[q].toRawBits())
            println("ieee ${names[q]}: ${if (bad[q] == 0) "побитово" else "РАСХОЖДЕНИЙ ${bad[q]}"} на $n парах " +
                "(NaN с другим узором бит: ${nanBits[q]})$detail")
        }
    } finally { cu.free(da); cu.free(db); cu.free(dc); cu.free(dout) }
}
