package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyDefinition
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.LinkPassExport
import io.github.some_example_name.physics.PhysicsConfig
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.exportLinkPass
import io.github.some_example_name.physics.linkPassCpu
import java.util.Locale
import kotlin.system.exitProcess

/**
 * ВСЕ ВАРИАНТЫ ЯДРА СВЯЗЕЙ links.cu ПРОТИВ KOTLIN (27.11.2026, docs/CUDA_PORT.md). Мир genomeBench даёт только вариант клеток
 * (так считает игра); остальные ветви links.cu — мышцы-кластеры (обычное ядро с множителем кластера, `scaled`, `soft`) и
 * утолщение волокна k = 0.5 и 1 — здесь, на квадратах из треугольников: у части клеток кластеры (сжат и расслаблен),
 * множители клеток, мягкость, волокна. Каждый вариант — в порядке по цветам (закон) и по номерам (COLOR_ORDER=0),
 * проходы вперёд и назад, сверка всех частиц побитово, флаги ядра — ноль.
 *
 * gradlew --no-daemon :physics-cuda:cudaKernelCheck   (нужен links.ptx — задача compileCudaKernels)
 */
fun main() {
    Locale.setDefault(Locale.ROOT)
    val ptx = CudaDriver::class.java.getResource("/cuda/links.ptx")?.readText()
        ?: run { println("CUDA_CHECK нет links.ptx: сначала compileCudaKernels"); exitProcess(2) }
    val cases = listOf(
        Case("кластеры", LinkPassExport.KIND_PLAIN, clusters = true),
        Case("кластеры и множители клеток", LinkPassExport.KIND_SCALED, clusters = true, cellScales = true),
        Case("кластеры и мягкость", LinkPassExport.KIND_SOFT, clusters = true, cellScales = true, softness = true),
        Case("клетки, волокно k=0.5", LinkPassExport.KIND_CELLS, cellScales = true, fibers = true, thicken = "0.5"),
        Case("клетки, волокно k=1", LinkPassExport.KIND_CELLS, cellScales = true, fibers = true, thicken = "1"),
        Case("клетки и мягкость, волокно k=0.5", LinkPassExport.KIND_SOFT_CELLS, cellScales = true, softness = true, fibers = true, thicken = "0.5"),
    )
    var allOk = true
    CudaDriver.open().use { cu ->
        val dev = cu.device(0)
        cu.usePrimaryContext(dev)
        println("CUDA_CHECK карта «${cu.deviceName(dev)}»")
        CudaLinkPass(cu, ptx, CudaLinkPass.KERNEL).use { gpu ->
            for (case in cases) for (colors in listOf(true, false)) {
                val ok = check(case, colors, gpu)
                if (!ok) allOk = false
            }
        }
    }
    println("CUDA_CHECK ИТОГ: " + if (allOk) "все варианты побитово" else "РАСХОЖДЕНИЯ")
    if (!allOk) exitProcess(1)
}

private class Case(val name: String, val kind: Int, val clusters: Boolean = false, val cellScales: Boolean = false,
                   val softness: Boolean = false, val fibers: Boolean = false, val thicken: String? = null)

private fun check(case: Case, colors: Boolean, gpu: CudaLinkPass): Boolean {
    val cfg = HashMap<String, String>()
    if (!colors) cfg["COLOR_ORDER"] = "0"
    case.thicken?.let { cfg["FIBER_THICKEN"] = it }
    val world = PhysicsWorld(PhysicsConfig(cfg))
    world.state.quiet = true
    world.sleepOn = false
    world.load(square(26, 0f, 0f, case.clusters).concat(square(9, 60f, 0f, case.clusters)))
    world.reset()
    val st = world.state
    if (case.clusters) for (m in 0 until world.muscleCount) world.setMuscleTarget(m, if (m % 2 == 0) 0.7f else 1.3f)
    for (i in 0 until st.n) {
        if (case.cellScales) { if (i % 3 == 0) world.setCellScale(i, 0.7f) else if (i % 7 == 0) world.setCellScale(i, 1.3f) }
        if (case.softness && i % 5 == 0) world.setSoftness(i, 2.0f)
        if (case.fibers && i % 2 == 0) world.setCellFiber(i, 0.8f, 0.6f)
    }
    repeat(6) { world.step() }
    // Встряска: связи обязаны двигать частицы, иначе сверка пустая.
    for (i in 0 until st.n) { st.px[i] += ((i * 37) % 11 - 5) * 0.02f; st.py[i] += ((i * 53) % 13 - 6) * 0.02f }
    val h = DT / SUBSTEPS
    val e = st.exportLinkPass(h)
    val label = "${case.name}, ${if (colors) "цвета" else "по номерам"}"
    if (e.kind != case.kind) { println("CUDA_CHECK $label: вариант ядра ${e.kind}, а ждали ${case.kind}"); return false }
    gpu.upload(e)
    val n = st.n
    val x0 = st.px.copyOf(n); val y0 = st.py.copyOf(n)
    val gx = FloatArray(n); val gy = FloatArray(n)
    var ok = true; var moved = 0
    for (p in 0 until 6) {
        val back = p % 2 == 1
        st.sweepBackwards = back
        st.linkPassCpu(h)
        gpu.run(back)
        gpu.readPositions(gx, gy)
        var bad = 0
        for (i in 0 until n) if (!sameBits(gx[i], st.px[i]) || !sameBits(gy[i], st.py[i])) bad++
        if (bad > 0) { ok = false; println("CUDA_CHECK $label, проход ${p + 1}: РАСХОЖДЕНИЙ $bad"); break }
    }
    for (i in 0 until n) if (st.px[i] != x0[i] || st.py[i] != y0[i]) moved++
    if (gpu.errors() != 0) { ok = false; println("CUDA_CHECK $label: флаги ядра ${gpu.errors()}") }
    if (moved < n / 10) { ok = false; println("CUDA_CHECK $label: проход сдвинул $moved частиц из $n — сверка пустая") }
    val steps = e.groupCount.toDouble() / e.blockCount
    if (ok) println("CUDA_CHECK %s: 6 проходов, %d частиц, шагов на блок %.1f — побитово".format(label, n, steps))
    return ok
}

/** Квадрат из треугольников; [muscle] — левая треть и правая четверть клеток — два мышечных кластера. */
private fun square(width: Int, shiftX: Float, shiftY: Float, muscle: Boolean): BodyDefinition {
    val n = width * width
    val triangles = ArrayList<IntArray>(); val edges = linkedSetOf<Pair<Int, Int>>()
    fun tri(a: Int, b: Int, c: Int) {
        triangles.add(intArrayOf(a, b, c))
        for ((i, j) in arrayOf(a to b, b to c, c to a)) edges.add(minOf(i, j) to maxOf(i, j))
    }
    for (r in 0 until width - 1) for (c in 0 until width - 1) {
        val a = r * width + c; tri(a, a + 1, a + width); tri(a + 1, a + width + 1, a + width)
    }
    val left = (0 until n).filter { muscle && it % width < width / 3 }.toIntArray()
    val right = (0 until n).filter { muscle && it % width >= width - width / 4 }.toIntArray()
    val isMuscle = BooleanArray(n) { it in left || it in right }
    val clusters = listOf(left, right).filter { it.isNotEmpty() }.toTypedArray()
    return BodyDefinition(FloatArray(n) { (it % width) + shiftX }, FloatArray(n) { (it / width) + shiftY },
        FloatArray(n) { 0.5f }, BooleanArray(n), isMuscle,
        edges.map { it.first }.toIntArray(), edges.map { it.second }.toIntArray(),
        triangles.map { it[0] }.toIntArray(), triangles.map { it[1] }.toIntArray(), triangles.map { it[2] }.toIntArray(),
        FloatArray(triangles.size) { 1f }, emptyArray(), clusters, 1f)
}
