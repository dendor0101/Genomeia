package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.SubstepExport
import io.github.some_example_name.physics.blockIterationReference
import io.github.some_example_name.physics.bucketStageReference
import io.github.some_example_name.physics.drainIntegrateMarks
import io.github.some_example_name.physics.exportSubstep
import io.github.some_example_name.physics.nearListOf
import java.util.Locale
import kotlin.system.exitProcess

/**
 * ЭТАП 2: ОБХОД БЛОКОВ ПОДШАГА НА КАРТЕ ПРОТИВ KOTLIN (27.11.2026, CUDA_PORT.md).
 *
 * Мир — как у cudaLinkBench (тела геномов, дыхание, закон цветов), встряхнут; изгиб включён (уровень 4), чтобы его ядро
 * работало. Три части:
 * 1. По стадиям, в порядке подшага: блоки — интегрирование, связи, створки, ранние пределы, площади, изгибы, кости,
 *    поздние пределы; швы — те же без интегрирования; общий предел — блоки, затем швы. После каждой стадии — все x и y
 *    побитово (после интегрирования ещё prevX, prevY, vy и касание пола), после ранних пределов — списки у порога, в конце
 *    — число поправок пределом (linkCapHits).
 * 2. Обход целиком [passes] раз (направление связей чередуется, как по подшагам): Kotlin — solveBlockedIteration с общим
 *    пределом, карта — блоки одним запуском, швы, общий предел; после каждого — те же сверки.
 * 3. Время обхода: Kotlin в один поток и на воркерах, карта.
 * Флаги ядер — ноль; событие топологии (разрыв) — провал сверки: его карта не исполняет.
 *
 * gradlew --no-daemon :physics-cuda:cudaSubstepCheck -Pcells=20000 -PmaxBody=1000   (нужен substep.ptx — compileCudaKernels)
 * -Dcuda.bounds=1 — рамка мира впритык к телам: интегрирование упирается в неё (частицы, кости).
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 20_000
    val maxBody = args.getOrNull(1)?.toIntOrNull() ?: 1000
    val passes = (args.getOrNull(2)?.toIntOrNull() ?: 10).coerceAtLeast(1)
    val workers = args.getOrNull(3)?.toIntOrNull() ?: 8
    val warm = args.getOrNull(4)?.toIntOrNull() ?: 30
    val ptx = CudaDriver::class.java.getResource("/cuda/substep.ptx")?.readText()
        ?: run { println("CUDA_SUBSTEP нет substep.ptx: сначала compileCudaKernels"); exitProcess(2) }
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    val (world, breathing) = genomeWorld(cells, maxBody, pool)
    for (tick in 0 until warm) { breathe(world, breathing, tick); world.step() }
    val st = world.world.state
    // Встряска — в долях средней длины связи (-Dcuda.jitter, по умолчанию 0.02): абсолютная встряска замера связей (±0.02)
    // здесь вытягивала за предел почти весь контур и рвала связи, а событие топологии карта не исполняет.
    val meanRest = meanRest(st)
    val shake = (System.getProperty("cuda.jitter")?.toFloatOrNull() ?: 0.02f) * meanRest
    scaledJitter(st, shake)
    st.bendLevel = 4
    if (System.getProperty("cuda.bounds") == "1") tightBounds(st, 0.05f * meanRest)
    val h = DT / SUBSTEPS
    val e0 = st.exportSubstep(h)
    println("CUDA_SUBSTEP мир: частиц ${st.n}, блоков ${e0.blockCount}, наборов швов ${e0.bucketCount - e0.seam}, " +
        "порядок ${if (st.colorOrderOn) "по цветам" else "по номерам"}; связи ${e0.links.items.size} (шагов на набор " +
        "%.1f), площади ${e0.areas.items.size}, изгибы ${e0.bends.items.size}, створки ${e0.flaps.items.size}, костей ${e0.boneList.size} (крупнейшая ${(0 until e0.memberStart.size - 1).maxOfOrNull { e0.memberStart[it + 1] - e0.memberStart[it] } ?: 0} клеток), "
            .format(e0.links.groupCount.toDouble() / e0.bucketCount) +
        "пределов ${e0.limItems.size}; рамка ${e0.boundsOn}, разрывы ${e0.tearingOn}, учёт импульса ${e0.cancelSpinOn}, " +
        "ранний предел ${e0.maxlenEarly}; средняя длина связи %.4f, встряска ±%.5f".format(meanRest, shake))
    var allOk = true
    CudaDriver.open().use { cu ->
        val dev = cu.device(0)
        cu.usePrimaryContext(dev)
        CudaSubstep(cu, ptx).use { gpu ->
            println("CUDA_SUBSTEP карта «${cu.deviceName(dev)}», регистров у ядра блока ${gpu.registers}")
            if (!byStages(st, gpu, h)) allOk = false
            if (!whole(st, gpu, h, passes)) allOk = false
            times(st, gpu, h, pool)
        }
    }
    println("CUDA_SUBSTEP ИТОГ: " + if (allOk) "всё побитово" else "РАСХОЖДЕНИЯ")
    if (!allOk) exitProcess(1)
}

private val STAGE_NAMES = arrayOf("интегрирование", "связи", "створки", "ранние пределы", "площади", "изгибы", "кости",
    "поздние пределы", "общий предел")

/** Часть 1: стадия за стадией, в порядке подшага. */
private fun byStages(st: BodyState, gpu: CudaSubstep, h: Float): Boolean {
    st.sweepBackwards = !st.sweepBackwards
    val marks0 = st.drainIntegrateMarks().first
    gpu.upload(st.exportSubstep(h), marks0)
    val caps0 = st.linkCapHits
    val dead0 = deadLinks(st)
    val order = listOf(0, 1, 2, 3, 4, 5, 6, 7).map { it to false } + listOf(1, 2, 3, 4, 5, 6, 7).map { it to true } +
        listOf(8 to false, 8 to true)
    for ((stage, seams) in order) {
        val x0 = st.px.copyOf(st.n); val y0 = st.py.copyOf(st.n)
        st.bucketStageReference(stage, h, seams)
        gpu.stage(stage, st.sweepBackwards, seams)
        val name = STAGE_NAMES[stage] + if (seams) " (швы)" else ""
        if (!noErrors(gpu, name, st, dead0)) return false
        if (!samePositions(st, gpu, name)) {
            explainMismatch(st, gpu, x0, y0, caps0)
            return false
        }
        if (stage == SubstepExport.STAGE_INTEGRATE && !sameIntegration(st, gpu, name)) return false
        if (stage == SubstepExport.STAGE_LIMITS_EARLY && !sameNear(st, gpu, name, seams)) return false
        var moved = 0
        for (i in 0 until st.n) if (st.px[i] != x0[i] || st.py[i] != y0[i]) moved++
        println("CUDA_SUBSTEP $name: сдвинуто $moved частиц — побитово")
    }
    val caps = st.linkCapHits - caps0
    if (gpu.capHits() != caps) { println("CUDA_SUBSTEP поправок пределом: карта ${gpu.capHits()}, Kotlin $caps"); return false }
    if (!sameMarks(st, gpu, "по стадиям", marks0)) return false
    println("CUDA_SUBSTEP по стадиям: поправок пределом $caps — как у Kotlin")
    return true
}

/** Часть 2: обход целиком [passes] раз подряд. */
private fun whole(st: BodyState, gpu: CudaSubstep, h: Float, passes: Int): Boolean {
    val marks0 = st.drainIntegrateMarks().first
    gpu.upload(st.exportSubstep(h), marks0)
    val caps0 = st.linkCapHits
    val dead0 = deadLinks(st)
    for (p in 0 until passes) {
        st.sweepBackwards = !st.sweepBackwards
        st.slowConstraintsNow = true
        st.blockIterationReference(h)
        gpu.iteration(st.sweepBackwards, slow = true)
        val name = "обход ${p + 1}"
        if (!noErrors(gpu, name, st, dead0) || !samePositions(st, gpu, name) || !sameIntegration(st, gpu, name)) return false
    }
    val caps = st.linkCapHits - caps0
    if (gpu.capHits() != caps) { println("CUDA_SUBSTEP поправок пределом: карта ${gpu.capHits()}, Kotlin $caps"); return false }
    if (!sameMarks(st, gpu, "обход", marks0)) return false
    println("CUDA_SUBSTEP обход целиком: $passes раз, поправок пределом $caps — побитово")
    return true
}

/** Разбор расхождения стадии: кто сдвинул первую расходящуюся частицу, поправки пределом, флаги ядра, блоки. */
private fun explainMismatch(st: BodyState, gpu: CudaSubstep, x0: FloatArray, y0: FloatArray, caps0: Int) {
    val n = st.n
    val gx = FloatArray(n); val gy = FloatArray(n)
    gpu.readPositions(gx, gy)
    var cardOnly = 0; var kotlinOnly = 0; var both = 0
    val badBlocks = HashSet<Int>()
    val e = gpu.e
    for (i in 0 until n) {
        if (sameBits(gx[i], st.px[i]) && sameBits(gy[i], st.py[i])) continue
        val cardMoved = !sameBits(gx[i], x0[i]) || !sameBits(gy[i], y0[i])
        val cpuMoved = !sameBits(st.px[i], x0[i]) || !sameBits(st.py[i], y0[i])
        if (cardMoved && cpuMoved) both++ else if (cardMoved) cardOnly++ else kotlinOnly++
        var b = 0
        while (b + 1 < e.firstParticle.size && e.firstParticle[b + 1] <= i) b++
        badBlocks.add(b)
    }
    println("CUDA_SUBSTEP   разбор: сдвинула только карта $cardOnly, только Kotlin $kotlinOnly, оба по-разному $both; " +
        "блоков с расхождением ${badBlocks.size}; поправок пределом: карта ${gpu.capHits()}, Kotlin ${st.linkCapHits - caps0}; " +
        "флаги ядра ${gpu.errors()}")
}

private fun samePositions(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val n = st.n
    val gx = FloatArray(n); val gy = FloatArray(n)
    gpu.readPositions(gx, gy)
    return sameFloats(name, "x, y", n, { i -> gx[i] to gy[i] }, { i -> st.px[i] to st.py[i] })
}

private fun sameIntegration(st: BodyState, gpu: CudaSubstep, name: String): Boolean {
    val n = st.n
    val ax = FloatArray(n); val ay = FloatArray(n); val vy = FloatArray(n)
    gpu.readPrev(ax, ay); gpu.readVy(vy)
    if (!sameFloats(name, "prevX, prevY", n, { i -> ax[i] to ay[i] }, { i -> st.prevX[i] to st.prevY[i] })) return false
    if (!sameFloats(name, "vy", n, { i -> vy[i] to vy[i] }, { i -> st.vy[i] to st.vy[i] })) return false
    val contact = gpu.readInContact()
    for (i in 0 until n) if ((contact[i].toInt() != 0) != st.inContact[i]) {
        println("CUDA_SUBSTEP $name: касание пола расходится у частицы #$i"); return false
    }
    return true
}

private inline fun sameFloats(name: String, what: String, n: Int, gpu: (Int) -> Pair<Float, Float>,
                              cpu: (Int) -> Pair<Float, Float>): Boolean {
    var bad = 0; var first = -1
    for (i in 0 until n) {
        val (gx, gy) = gpu(i); val (cx, cy) = cpu(i)
        if (!sameBits(gx, cx) || !sameBits(gy, cy)) { bad++; if (first < 0) first = i }
    }
    if (bad == 0) return true
    val (gx, gy) = gpu(first); val (cx, cy) = cpu(first)
    println("CUDA_SUBSTEP $name: $what РАСХОДЯТСЯ у $bad частиц — первая #$first: карта (%08x, %08x), Kotlin (%08x, %08x)"
        .format(gx.toRawBits(), gy.toRawBits(), cx.toRawBits(), cy.toRawBits()))
    return false
}

/** Списки у порога после ранних пределов: состав и порядок у каждого набора. */
private fun sameNear(st: BodyState, gpu: CudaSubstep, name: String, seams: Boolean): Boolean {
    val e = gpu.e
    val (all, counts) = gpu.nearLists()
    var items = 0
    val from = if (seams) e.seam else 0
    val to = if (seams) e.bucketCount else e.blockCount
    for (b in from until to) {
        if (e.active[b].toInt() == 0) continue
        val cpu = st.nearListOf(b)
        val card = all.copyOfRange(e.limStart[b], e.limStart[b] + counts[b])
        if (!cpu.contentEquals(card)) {
            println("CUDA_SUBSTEP $name: список у порога набора $b расходится — карта ${card.size} (${card.take(8)}), " +
                "Kotlin ${cpu.size} (${cpu.take(8)})")
            return false
        }
        items += cpu.size
    }
    println("CUDA_SUBSTEP $name: списки у порога — $items связей, как у Kotlin")
    return true
}

/** Отметки интегрирования: удержанные рамкой частицы и кости, задевшие рамку. */
private fun sameMarks(st: BodyState, gpu: CudaSubstep, name: String, before: BooleanArray): Boolean {
    val (blocked, bones) = st.drainIntegrateMarks()
    val gBlocked = gpu.readBlocked()
    var held = 0
    for (i in 0 until st.n) {
        if ((gBlocked[i].toInt() != 0) != blocked[i]) { println("CUDA_SUBSTEP $name: отметка рамки расходится у частицы #$i"); return false }
        if (blocked[i] && !before[i]) held++
    }
    val gBones = gpu.readBoneHits()
    val cardBones = gBones.indices.filter { gBones[it].toInt() != 0 }
    if (cardBones != bones.toList()) { println("CUDA_SUBSTEP $name: кости у рамки — карта $cardBones, Kotlin ${bones.toList()}"); return false }
    if (held > 0 || bones.isNotEmpty()) println("CUDA_SUBSTEP $name: рамка держала $held частиц и ${bones.size} костей — как у Kotlin")
    return true
}

/**
 * Флаги ядер — ноль. Событие топологии (флаг 4: разрыв, раздавливание) карта не исполняет, а Kotlin исполняет: дальше
 * сверять нечего, сцена для этой сверки не годится (рвёт связи [порванных с начала части]).
 */
private fun noErrors(gpu: CudaSubstep, name: String, st: BodyState, dead0: Int): Boolean {
    val err = gpu.errors()
    if (err == 0) return true
    val events = gpu.eventAt().withIndex().filter { it.value >= 0 }
    val at = events.take(5).map { "набор ${it.index} @${it.value}" }
    println("CUDA_SUBSTEP $name: флаги ядра $err${if (events.isNotEmpty()) " — события в ${events.size} наборах: $at" else ""}; " +
        "Kotlin порвал связей с начала части: ${deadLinks(st) - dead0}")
    return false
}

/** Средняя длина покоя живых связей. */
private fun meanRest(st: BodyState): Float {
    var sum = 0.0; var count = 0
    for (c in 0 until st.conCount) if (!st.conDead[c]) { sum += st.conRest[c]; count++ }
    return if (count == 0) 1.0f else (sum / count).toFloat()
}

/** Детерминированная встряска на ±[amp] по каждой оси (узор — как у jitter замера связей). */
private fun scaledJitter(st: BodyState, amp: Float) {
    for (i in 0 until st.n) {
        st.px[i] += ((i * 37) % 11 - 5) / 5.0f * amp
        st.py[i] += ((i * 53) % 13 - 6) / 6.0f * amp
    }
}

/** Порванных связей (conDead) в мире. */
private fun deadLinks(st: BodyState): Int { var d = 0; for (c in 0 until st.conCount) if (st.conDead[c]) d++; return d }

/**
 * Рамка мира впритык к телам: на [inset] внутрь от крайних краёв частиц (x ± радиус). Крайние частицы упираются в неё при
 * интегрировании, а сдвиг рамкой — не больше [inset] (доли длины связи), чтобы она не рвала связи: событие топологии
 * карта не исполняет. Рамка в 0.3 от крайних центров (первая попытка 27.11) сдвигала частицы на десять длин связи — Kotlin
 * порвал 482 связи.
 */
private fun tightBounds(st: BodyState, inset: Float) {
    var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    for (i in 0 until st.n) {
        val r = st.radius[i]
        minX = minOf(minX, st.px[i] - r); maxX = maxOf(maxX, st.px[i] + r)
        minY = minOf(minY, st.py[i] - r); maxY = maxOf(maxY, st.py[i] + r)
    }
    st.boundsMinX = minX + inset; st.boundsMaxX = maxX - inset; st.boundsMinY = minY + inset; st.boundsMaxY = maxY - inset
    st.boundsOn = true
}

/** Часть 3: время обхода. */
private fun times(st: BodyState, gpu: CudaSubstep, h: Float, pool: PhysicsWorkers?) {
    fun measure(reps: Int, run: () -> Unit): Double {
        repeat(reps) { run() }
        val samples = DoubleArray(3) {
            val t = System.nanoTime(); repeat(reps) { run() }
            (System.nanoTime() - t) / 1e6 / reps
        }
        samples.sort()
        return samples[1]
    }
    fun pass() { st.sweepBackwards = !st.sweepBackwards; st.slowConstraintsNow = true; st.blockIterationReference(h) }
    val saved = st.workers
    st.workers = null
    val one = measure(10, ::pass)
    var many = Double.NaN
    if (pool != null) { st.workers = pool; many = measure(20, ::pass) }
    st.workers = saved
    gpu.upload(st.exportSubstep(h))
    var back = false
    val run = { back = !back; gpu.iteration(back, slow = true) }
    gpu.timed(20, run)
    val estimate = gpu.timed(20, run)
    val reps = (100.0 / maxOf(estimate, 1e-3)).toInt().coerceIn(20, 100_000)
    val samples = DoubleArray(3) { gpu.timed(reps, run) }.sorted()
    println("CUDA_SUBSTEP время обхода: Kotlin %.3f мс в один поток, %.3f мс на %s; карта %.4f мс (%.4f–%.4f), %d нитей"
        .format(one, many, if (pool != null) "${pool.count} воркерах" else "—", samples[1], samples[0], samples[2], gpu.threads))
    // Из чего складывается время карты: части обхода и каждая стадия отдельным запуском (с загрузкой блока в общую память).
    fun median(r: () -> Unit): Double { gpu.timed(20, r); return DoubleArray(3) { gpu.timed(reps, r) }.sorted()[1] }
    val parts = listOf<Pair<String, () -> Unit>>(
        "блоки одним запуском" to { back = !back; gpu.blockPass(back, slow = true) },
        "швы одним запуском" to { back = !back; gpu.seamPass(back, slow = true) },
        "общий предел, блоки" to { gpu.stage(SubstepExport.STAGE_LIMITS_GLOBAL, false, seams = false) },
        "общий предел, швы" to { gpu.stage(SubstepExport.STAGE_LIMITS_GLOBAL, false, seams = true) },
    )
    println("CUDA_SUBSTEP   части: " + parts.joinToString("; ") { (name, r) -> "%s %.4f".format(name, median(r)) })
    for (seams in listOf(false, true)) {
        val line = (if (seams) 1..8 else 0..8).joinToString("; ") { s ->
            "%s %.4f".format(STAGE_NAMES[s], median { back = !back; gpu.stage(s, back, seams) })
        }
        println("CUDA_SUBSTEP   стадии ${if (seams) "швов" else "блоков"} по отдельности: $line")
    }
}
