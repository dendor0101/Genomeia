package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsJob
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.StageSteps
import io.github.some_example_name.physics.areasPassCpu
import io.github.some_example_name.physics.bendsPassCpu
import io.github.some_example_name.physics.bonesPassCpu
import io.github.some_example_name.physics.exportBones
import io.github.some_example_name.physics.exportBlockStages
import io.github.some_example_name.physics.flapsPassCpu
import io.github.some_example_name.physics.linkPassBlocks
import java.util.Locale
import kotlin.system.exitProcess

/**
 * ЭТАП 2, КУСОК 1: ПЛОЩАДИ, ИЗГИБЫ И СТВОРКИ НА КАРТЕ ПРОТИВ KOTLIN (27.11.2026, CUDA_PORT.md).
 *
 * Мир — как у cudaLinkBench (тела геномов, дыхание, закон цветов). По каждой стадии: [passes] проходов Kotlin (то же ядро
 * блока, что в подшаге) и карты подряд, после каждого — все x и y побитово; флаги ядра — ноль; затем время: Kotlin в один
 * поток и на воркерах, карта — только ядро.
 *
 * gradlew --no-daemon :physics-cuda:cudaStageCheck -Pcells=20000 -PmaxBody=1000   (нужен stages.ptx — compileCudaKernels)
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 20_000
    val maxBody = args.getOrNull(1)?.toIntOrNull() ?: 1000
    val passes = (args.getOrNull(2)?.toIntOrNull() ?: 10).coerceAtLeast(1)
    val workers = args.getOrNull(3)?.toIntOrNull() ?: 8
    val warm = args.getOrNull(4)?.toIntOrNull() ?: 30
    val ptx = CudaDriver::class.java.getResource("/cuda/stages.ptx")?.readText()
        ?: run { println("CUDA_STAGES нет stages.ptx: сначала compileCudaKernels"); exitProcess(2) }
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    val (world, breathing) = genomeWorld(cells, maxBody, pool)
    for (tick in 0 until warm) { breathe(world, breathing, tick); world.step() }
    val st = world.world.state
    // Встряска: в покое стадии почти ничего не двигают, и сверка была бы пустой.
    jitter(st)
    // Изгиб в мире по умолчанию выключен (уровень 0, клавиша E в игре): для сверки — уровень 4 (податливость 1e-6),
    // иначе ядро изгиба не запускалось бы и проверка была бы пустой.
    st.bendLevel = 4
    val h = DT / SUBSTEPS
    val e0 = st.exportBlockStages(h)
    fun line(name: String, s: StageSteps) = "%s — %d шт., шагов на блок %.1f".format(name, s.items.size, s.groupCount.toDouble() / e0.blockCount)
    println("CUDA_STAGES мир: частиц ${st.n}, блоков ${e0.blockCount}, порядок ${if (st.colorOrderOn) "по цветам" else "по номерам"}; " +
        listOf(line("площади", e0.areas), line("изгибы", e0.bends), line("створки", e0.flaps)).joinToString("; "))
    var allOk = true
    CudaDriver.open().use { cu ->
        val dev = cu.device(0)
        cu.usePrimaryContext(dev)
        println("CUDA_STAGES карта «${cu.deviceName(dev)}»")
        CudaStagePass(cu, ptx).use { gpu ->
            val stages = listOf(
                Stage("площади", { st.areasPassCpu(h) }, { b -> st.areasPassCpu(h, b, b + 1) }) { gpu.areas() },
                Stage("изгибы", { st.bendsPassCpu(h) }, { b -> st.bendsPassCpu(h, b, b + 1) }) { gpu.bends() },
                Stage("створки", { st.flapsPassCpu(h) }, { b -> st.flapsPassCpu(h, b, b + 1) }) { gpu.flaps() },
                Stage("кости", { st.bonesPassCpu() }, { b -> st.bonesPassCpu(b, b + 1) }) { gpu.bones() },
            )
            for (stage in stages) {
                gpu.upload(st.exportBlockStages(h))
                gpu.uploadBones(st.exportBones())
                if (!bits(st, gpu, stage, passes)) allOk = false
                if (gpu.errors() != 0) { allOk = false; println("CUDA_STAGES ${stage.name}: флаги ядра ${gpu.errors()}") }
                times(st, gpu, stage, pool)
            }
        }
    }
    println("CUDA_STAGES ИТОГ: " + if (allOk) "все стадии побитово" else "РАСХОЖДЕНИЯ")
    if (!allOk) exitProcess(1)
}

private class Stage(val name: String, val cpu: () -> Unit, val cpuBlock: (Int) -> Unit, val gpu: () -> Unit)

private fun bits(st: BodyState, gpu: CudaStagePass, stage: Stage, passes: Int): Boolean {
    val n = st.n
    val x0 = st.px.copyOf(n); val y0 = st.py.copyOf(n)
    val gx = FloatArray(n); val gy = FloatArray(n)
    for (p in 0 until passes) {
        stage.cpu(); stage.gpu()
        gpu.readPositions(gx, gy)
        var bad = 0; var first = -1
        for (i in 0 until n) if (!sameBits(gx[i], st.px[i]) || !sameBits(gy[i], st.py[i])) { bad++; if (first < 0) first = i }
        if (bad > 0) {
            println("CUDA_STAGES ${stage.name}, проход ${p + 1}: РАСХОЖДЕНИЙ $bad — первая частица #$first: карта (%08x, %08x), Kotlin (%08x, %08x)"
                .format(gx[first].toRawBits(), gy[first].toRawBits(), st.px[first].toRawBits(), st.py[first].toRawBits()))
            return false
        }
    }
    var moved = 0
    for (i in 0 until n) if (st.px[i] != x0[i] || st.py[i] != y0[i]) moved++
    println("CUDA_STAGES ${stage.name}: $passes проходов, сдвинуто $moved частиц из $n — побитово")
    return true
}

private fun times(st: BodyState, gpu: CudaStagePass, stage: Stage, pool: PhysicsWorkers?) {
    fun measure(reps: Int, run: () -> Unit): Double {
        repeat(reps) { run() }
        val t = System.nanoTime(); repeat(reps) { run() }
        return (System.nanoTime() - t) / 1e6 / reps
    }
    val estimate = measure(5, stage.cpu)
    val reps = (150.0 / maxOf(estimate, 1e-3)).toInt().coerceIn(5, 100_000)
    val one = measure(reps, stage.cpu)
    var many = Double.NaN
    if (pool != null) {
        val blocks = st.linkPassBlocks
        val job = PhysicsJob { k, _ -> stage.cpuBlock(k) }
        many = measure(reps) { pool.run(blocks, job) }
    }
    gpu.timed(20, stage.gpu)
    val gpuEstimate = gpu.timed(20, stage.gpu)
    val gpuReps = (100.0 / maxOf(gpuEstimate, 1e-3)).toInt().coerceIn(20, 100_000)
    gpu.timed(gpuReps, stage.gpu)
    val samples = DoubleArray(3) { gpu.timed(gpuReps, stage.gpu) }.sorted()
    println("CUDA_STAGES %s: Kotlin %.4f мс в один поток, %.4f мс на %s; карта %.4f мс (%.4f–%.4f)"
        .format(stage.name, one, many, if (pool != null) "${pool.count} воркерах" else "—", samples[1], samples[0], samples[2]))
}
