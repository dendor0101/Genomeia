package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.LinkPassExport
import io.github.some_example_name.physics.PhysicsJob
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.exportLinkPass
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.lab.stands.GenomeEntry
import io.github.some_example_name.physics.lab.stands.StandBody
import io.github.some_example_name.physics.lab.stands.StandWorld
import io.github.some_example_name.physics.linkPassBlocks
import io.github.some_example_name.physics.linkPassByGroups
import io.github.some_example_name.physics.linkPassCpu
import io.github.some_example_name.physics.linkPassInOrder
import io.github.some_example_name.physics.stageDepths
import java.util.Locale
import java.util.Random
import kotlin.math.sqrt

/**
 * ЭТАП 1 ОПЫТА С CUDA (26.11.2026, docs/CUDA_PORT.md): проход связей блоков на карте против Kotlin.
 *
 * МИР — как у genomeBench: тела настоящих геномов (GenomeBodies) с тем же зерном отбора, рядами с запасом, мышцы «дышат»,
 * сон выключен; [warm] тиков настоящего решателя, чтобы положения и множители мышц были живыми, а не позой покоя.
 *
 * ЧТО ПРОВЕРЯЕТСЯ.
 *  1. Биты: [passes] проходов связей (направление чередуется, как sweepBackwards в подшаге) — Kotlin (linkPassCpu, то же
 *     ядро блока, что в решателе) над миром и ядро block_links над копией на карте; после каждого прохода — все x и y
 *     побитово.
 *  2. Крайние входы: совпавшие частицы (длина 0), неподвижные пары (w = 0), денормали в положениях и массах, −0 — те же
 *     проходы над испорченной копией.
 *  3. Время на проход: Kotlin в один поток, Kotlin на [workers] воркерах (блок — задание: блоки не делят частиц), карта —
 *     только ядро (события CUDA) и карта с перекладкой положений туда и обратно на каждом проходе.
 *
 *  4. Только с мышцами (вариант клеток): ветви закона, которых дыхание не задевает (lawCheck).
 *  5. Опыт для решения автора — порядок по цветам (ColorOrder.kt): биты против Kotlin в том же порядке и время.
 *
 * Без links.ptx (нет CUDA Toolkit) — ручной PTX: [mode] plain — обычная связь (links_plain.ptx и links_plain_staged.ptx),
 * мир без мышечных команд и встряхнут; cells — связь игры (links_cells.ptx: клетки, мягкость, волокно при k = 0), мир дышит.
 *
 * gradlew --no-daemon :physics-cuda:cudaLinkBench -Pcells=20000 -PmaxBody=1000 -Ppasses=20 -Pworkers=8 -Pwarm=30 [-Pmode=cells]
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 20_000
    val maxBody = args.getOrNull(1)?.toIntOrNull() ?: 1000
    val passes = (args.getOrNull(2)?.toIntOrNull() ?: 20).coerceAtLeast(2)
    val workers = args.getOrNull(3)?.toIntOrNull() ?: 8
    val warm = args.getOrNull(4)?.toIntOrNull() ?: 30
    // Без links.ptx — какой ручной PTX гонять: plain — обычная связь, мир без мышечных команд; cells — связь игры (клетки,
    // волокно), мир «дышит», как у genomeBench.
    val mode = args.getOrNull(5) ?: "plain"

    // Полное ядро (links.cu, nvcc) — если собрано; иначе ручной PTX. У обычной связи мир без мышечных команд (решатель идёт
    // ядром solveDistanceConstraint), а положения встряхнуты, чтобы проход связей их действительно двигал.
    val full = CudaDriver::class.java.getResource("/cuda/links.ptx")?.readText()
    val cellsHand = full == null && mode == "cells"
    val breathes = full != null || cellsHand
    val kernels = when {
        full != null -> listOf(CudaLinkPass.KERNEL)
        cellsHand -> listOf(CudaLinkPass.KERNEL_CELLS)
        // Оба ручных обычной связи: по номеру связи (links_plain) и с записями связей блока в общей памяти (staged).
        else -> listOf(CudaLinkPass.KERNEL_PLAIN, CudaLinkPass.KERNEL_PLAIN_STAGED)
    }
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    val t0 = System.nanoTime()
    val (world, breathing) = genomeWorld(cells, maxBody, pool)
    val built = (System.nanoTime() - t0) / 1e9
    for (tick in 0 until warm) { if (breathes) breathe(world, breathing, tick); world.step() }
    val st = world.world.state
    if (!breathes) jitter(st)
    val h = DT / SUBSTEPS
    val e = st.exportLinkPass(h)
    report(st, e, built, warm)

    val handKinds = if (cellsHand) setOf(LinkPassExport.KIND_CELLS, LinkPassExport.KIND_SOFT_CELLS) else setOf(LinkPassExport.KIND_PLAIN)
    val ptx = CudaDriver::class.java.getResource(CudaLinkPass.ptxResource(kernels[0]))
    if (ptx == null || (full == null && e.kind !in handKinds)) {
        println("CUDA_LINKS ядро не собрано (нужен CUDA Toolkit, задача compileCudaKernels) — только Kotlin")
        cpuTimes(st, h, passes, pool, e)
        return
    }
    if (full == null) println("CUDA_LINKS links.ptx нет — ручной PTX: " +
        if (cellsHand) "связь клеток (links_cells.ptx), мир дышит" else "только обычная связь, мир без мышечных команд")
    CudaDriver.open().use { cu ->
        val dev = cu.device(0)
        cu.usePrimaryContext(dev)
        val v = cu.driverVersion
        println("CUDA_LINKS карта «${cu.deviceName(dev)}», драйвер CUDA ${v / 1000}.${v % 1000 / 10}")
        var allBits = true
        cpuTimes(st, h, passes, pool, e)
        val solver = { back: Boolean -> st.sweepBackwards = back; st.linkPassCpu(h) }
        for ((k, kernel) in kernels.withIndex()) {
            val text = CudaDriver::class.java.getResource(CudaLinkPass.ptxResource(kernel))!!.readText()
            CudaLinkPass(cu, text, kernel).use { gpu ->
                gpu.upload(st.exportLinkPass(h))
                println("CUDA_LINKS ядро $kernel: регистров на нить ${gpu.registers}, общей памяти ${gpu.staticShared}" +
                    (if (gpu.staged) " + ${gpu.stagedShared} (записи ${gpu.maxBlockLinks} связей, ${gpu.maxBlockLevels} уровней)" else "") +
                    " байт, нитей на блок ${gpu.autoThreads}")
                if (!bitCheck(st, gpu, passes, st.sweepBackwards, gpu.autoThreads, "", solver)) allBits = false
                gpuTimes(st, gpu, passes, gpu.autoThreads, "")
                if (gpu.errors() != 0) { allBits = false; println("CUDA_LINKS флаги ядра ${gpu.errors()}") }
                if (k == kernels.lastIndex) {
                    if (!edgeCheck(st, h, gpu)) allBits = false
                    if (breathes && !lawCheck(st, h, gpu, passes, solver)) allBits = false
                    if (gpu.errors() != 0) { allBits = false; println("CUDA_LINKS флаги ядра ${gpu.errors()}") }
                }
            }
        }
        println("CUDA_LINKS ИТОГ: биты ${if (allBits) "сошлись на всех проходах всех ядер" else "РАЗОШЛИСЬ"}")
        var colorBits = true
        for (kernel in kernels) if (!colorOrder(st, h, cu, kernel, passes)) colorBits = false
        println("CUDA_LINKS ИТОГ ПО ЦВЕТАМ: карта и Kotlin в том же порядке — " +
            if (colorBits) "побитово на всех проходах всех ядер" else "РАЗОШЛИСЬ")
    }
}

/**
 * Опыт для решения автора (ColorOrder.kt): тот же проход в порядке по цветам — другие биты, поэтому эталон здесь не
 * решатель, а Kotlin в том же порядке (linkPassByGroups). Время — на разном числе нитей: цвет у блока — сотни связей.
 * Положения после опыта уже не те, что у решателя, поэтому он идёт последним.
 */
private fun colorOrder(st: BodyState, h: Float, cu: CudaDriver, kernel: String, passes: Int): Boolean {
    val text = CudaDriver::class.java.getResource(CudaLinkPass.ptxResource(kernel))!!.readText()
    var allBits = true
    CudaLinkPass(cu, text, kernel).use { gpu ->
        for (threads in intArrayOf(32, 64, 128, 256)) {
            val ec = st.exportLinkPass(h).colored()
            gpu.upload(ec)
            val label = "$kernel по цветам, нитей $threads"
            if (!bitCheck(st, gpu, passes, st.sweepBackwards, threads, label) { back -> st.linkPassByGroups(ec, back) }) allBits = false
            gpuTimes(st, gpu, passes, threads, label)
            if (gpu.errors() != 0) { allBits = false; println("CUDA_LINKS флаги ядра ${gpu.errors()}") }
        }
    }
    return allBits
}

/** Мир тел настоящих геномов, как у genomeBench (тот же отбор и та же раскладка рядами); второе — тела с мышцами. */
internal fun genomeWorld(cells: Int, maxBody: Int, pool: PhysicsWorkers?): Pair<StandWorld, List<StandBody>> {
    val picked = pick(cells, 20, maxBody)
    require(picked.isNotEmpty()) { "нет тел от 20 до $maxBody клеток" }
    val shapes = picked.map { GenomeBodies.shape(it.slug) }
    val halfW = DoubleArray(shapes.size) { k -> shapes[k].lx.maxOf { kotlin.math.abs(it) } + MARGIN / 2 }
    val halfH = DoubleArray(shapes.size) { k -> shapes[k].ly.maxOf { kotlin.math.abs(it) } + MARGIN / 2 }
    val rowWidth = sqrt(shapes.indices.sumOf { 4 * halfW[it] * halfH[it] })
    val x = DoubleArray(shapes.size); val y = DoubleArray(shapes.size)
    var cx = 0.0; var cy = 0.0; var rowH = 0.0
    for (k in shapes.indices) {
        if (cx > 0.0 && cx + 2 * halfW[k] > rowWidth) { cx = 0.0; cy += rowH; rowH = 0.0 }
        x[k] = cx + halfW[k]; y[k] = cy + halfH[k]
        cx += 2 * halfW[k]; if (2 * halfH[k] > rowH) rowH = 2 * halfH[k]
    }
    val mx = (x.min() + x.max()) / 2; val my = (y.min() + y.max()) / 2
    val w = StandWorld(pool).also { it.noSleep() }
    val bodies = shapes.indices.map { k -> w.body(shapes[k], x[k] - mx, y[k] - my) }
    return w to bodies
}

/** Тот же отбор, что у genomeBench (pickBodies): библиотека в случайном порядке с зерном 20261124, по кругу. */
private fun pick(cells: Int, minBody: Int, maxBody: Int): List<GenomeEntry> {
    val pool = GenomeBodies.entries.filter { it.cells in minBody..maxBody }.toMutableList()
    if (pool.isEmpty()) return emptyList()
    pool.shuffle(Random(20261124L))
    val picked = ArrayList<GenomeEntry>()
    var sum = 0; var k = 0
    while (sum < cells) { val e = pool[k % pool.size]; picked.add(e); sum += e.cells; k++ }
    return picked
}

/** Встряска положений (детерминированная): без мышечных команд тела лежат в покое, и проход связей ничего бы не двигал. */
internal fun jitter(st: BodyState) {
    for (i in 0 until st.n) {
        st.px[i] += ((i * 37) % 11 - 5) * 0.004f
        st.py[i] += ((i * 53) % 13 - 6) * 0.004f
    }
}

/** «Дыхание» мышц, как у genomeBench: команда 0.85…1.0, у каждого тела своя фаза. */
internal fun breathe(world: StandWorld, bodies: List<StandBody>, tick: Int) {
    for ((k, b) in bodies.withIndex()) {
        if (b.shape.muscleGroups == 0) continue
        val phase = 2 * Math.PI * tick / BREATH_TICKS + 0.7 * k
        world.muscles(b, (0.925 + 0.075 * StrictMath.cos(phase)).toFloat())
    }
}

private fun report(st: BodyState, e: LinkPassExport, built: Double, warm: Int) {
    var maxBlock = 0; var maxGroups = 0; var maxGroup = 0; var empty = 0
    for (b in 0 until e.blockCount) {
        maxBlock = maxOf(maxBlock, e.firstParticle[b + 1] - e.firstParticle[b])
        val groups = e.blockGroup[b + 1] - e.blockGroup[b]
        if (groups == 0) empty++
        maxGroups = maxOf(maxGroups, groups)
    }
    for (g in 0 until e.groupCount) maxGroup = maxOf(maxGroup, e.groupStart[g + 1] - e.groupStart[g])
    val kinds = KIND_NAMES
    println("CUDA_LINKS мир: частиц ${st.n}, связей решателя ${st.conCount}, в блоках ${e.linkOf.size}; собран за %.1f с, прогрев %d тиков; подшагов %d"
        .format(built, warm, SUBSTEPS))
    println("CUDA_LINKS блоки: ${e.blockCount} (без связей $empty), наибольший ${maxBlock} частиц; групп ${e.groupCount}, " +
        "в среднем %.1f связи на группу и %.1f группы на блок; наибольшая группа %d, больше всего групп у блока %d"
            .format(e.linkOf.size.toDouble() / maxOf(1, e.groupCount), e.groupCount.toDouble() / maxOf(1, e.blockCount - empty),
                maxGroup, maxGroups))
    println("CUDA_LINKS ядро: вариант ${kinds[e.kind]}, волокна ${if (e.conFiberC2.isNotEmpty()) "есть" else "нет"}, " +
        "утолщение ${e.fiberK}, alpha ${e.alpha}")
    // Для решения автора — не для ядра: сколько шагов на блок дала бы раскраска связей (ColorOrder.kt). Это другой порядок
    // Гаусса—Зейделя, то есть другие биты — правка закона, а не раскладки.
    val ec = e.colored()
    var colorsMax = 0; var biggest = 0
    for (b in 0 until ec.blockCount) colorsMax = maxOf(colorsMax, ec.blockGroup[b + 1] - ec.blockGroup[b])
    for (g in 0 until ec.groupCount) biggest = maxOf(biggest, ec.groupStart[g + 1] - ec.groupStart[g])
    println("CUDA_LINKS если раскрасить связи (другой порядок, другие биты): цветов на блок в среднем %.1f, наибольшее %d; наибольший цвет %d связей"
        .format(ec.groupCount.toDouble() / maxOf(1, e.blockCount - empty), colorsMax, biggest))
    // Остальные стадии блока (этап 2 перенесёт и их): те же цепочки или нет.
    for (d in st.stageDepths()) println(("CUDA_LINKS стадия «%s»: %d шт. в %d блоках; уровней на блок %.1f (наибольшее %d), " +
        "цветов %.1f (наибольшее %d)").format(d.name, d.items, d.blocks, d.levelsAvg, d.levelsMax, d.colorsAvg, d.colorsMax))
}

/** Проходы Kotlin ([cpu]: проход в заданную сторону) и карты подряд, сверка всех x и y после каждого. */
private fun bitCheck(st: BodyState, gpu: CudaLinkPass, passes: Int, backwardsFirst: Boolean, threads: Int, label: String,
                     cpu: (Boolean) -> Unit): Boolean {
    val n = st.n
    val gx = FloatArray(n); val gy = FloatArray(n)
    val tag = if (label.isEmpty()) "" else " ($label)"
    var ok = true
    for (p in 0 until passes) {
        val back = backwardsFirst != (p % 2 == 1)
        cpu(back)
        gpu.run(back, threads)
        gpu.readPositions(gx, gy)
        var bad = 0; var first = -1
        for (i in 0 until n) if (!sameBits(gx[i], st.px[i]) || !sameBits(gy[i], st.py[i])) { bad++; if (first < 0) first = i }
        if (bad > 0) {
            ok = false
            println("CUDA_LINKS$tag проход ${p + 1} (${if (back) "назад" else "вперёд"}): РАСХОЖДЕНИЙ $bad — первая частица #$first: " +
                "карта (%08x, %08x), Kotlin (%08x, %08x)".format(gx[first].toRawBits(), gy[first].toRawBits(),
                    st.px[first].toRawBits(), st.py[first].toRawBits()))
            if (p >= 2) break
        }
    }
    if (ok) println("CUDA_LINKS биты$tag: $passes проходов (вперёд и назад), все $n частиц — побитово")
    return ok
}

/**
 * Время Kotlin на проход: решатель (linkPassCpu) и для решения автора — цикл решателя в порядке уровней (те же биты) и в
 * порядке по цветам (другие биты): цена другого порядка на процессоре. Перед замером — сверка, что цикл в порядке
 * выгрузки (linkPassInOrder) считает то же, что эталон (решатель для уровней, linkPassByGroups для цветов).
 */
private fun cpuTimes(st: BodyState, h: Float, passes: Int, pool: PhysicsWorkers?, e: LinkPassExport) {
    val blocks = st.linkPassBlocks
    val ec = e.colored()
    val inOrder = e.kind == LinkPassExport.KIND_PLAIN || e.kind == LinkPassExport.KIND_CELLS || e.kind == LinkPassExport.KIND_SOFT_CELLS
    if (inOrder) {
        for (back in listOf(false, true)) {
            if (!sameResult(st, { st.sweepBackwards = back; st.linkPassCpu(h) }, { st.linkPassInOrder(e, back) }))
                println("CUDA_LINKS Kotlin по уровням циклом решателя (${if (back) "назад" else "вперёд"}): РАСХОДИТСЯ с решателем")
            if (!sameResult(st, { st.linkPassByGroups(ec, back) }, { st.linkPassInOrder(ec, back) }))
                println("CUDA_LINKS Kotlin по цветам циклом решателя (${if (back) "назад" else "вперёд"}): РАСХОДИТСЯ с эталоном")
        }
    }
    val solver = kotlinTimes(passes, pool, blocks, { st.sweepBackwards = it }) { _, from, to -> st.linkPassCpu(h, from, to) }
    val workers = if (pool != null) "воркеров ${pool.count}" else "без воркеров"
    println("CUDA_LINKS Kotlin (решатель): один поток %.3f мс на проход; %s: %.3f мс".format(solver.first, workers, solver.second))
    if (!inOrder) return
    val levels = kotlinTimes(passes, pool, blocks, {}) { back, from, to -> st.linkPassInOrder(e, back, from, to) }
    val colors = kotlinTimes(passes, pool, blocks, {}) { back, from, to -> st.linkPassInOrder(ec, back, from, to) }
    println("CUDA_LINKS Kotlin циклом решателя: по уровням (биты решателя) %.3f / %.3f мс; по цветам (другие биты) %.3f / %.3f мс (один поток / %s)"
        .format(levels.first, levels.second, colors.first, colors.second, workers))
}

/** Проход блоков [from, to) в заданную сторону — без упаковки аргументов (fun interface, а не лямбда с Boolean). */
private fun interface BlockPass { fun run(backwards: Boolean, from: Int, to: Int) }

/**
 * Время Kotlin на проход (направление чередуется): в один поток и на воркерах, мс. Как у карты — по времени, а не по числу
 * проходов: 27.11 двадцать проходов по 0.06–0.8 мс давали выбросы втрое (JIT и планировщик не успевали успокоиться), см.
 * [timeMedian].
 */
private fun kotlinTimes(passes: Int, pool: PhysicsWorkers?, blocks: Int, prepare: (Boolean) -> Unit,
                        pass: BlockPass): Pair<Double, Double> {
    val forward = PhysicsJob { k, _ -> pass.run(false, k, k + 1) }
    val backward = PhysicsJob { k, _ -> pass.run(true, k, k + 1) }
    val one = timeMedian(passes) { p -> val back = p % 2 == 1; prepare(back); pass.run(back, 0, blocks) }
    val many = if (pool == null) Double.NaN else
        timeMedian(passes) { p -> val back = p % 2 == 1; prepare(back); pool.run(blocks, if (back) backward else forward) }
    return one to many
}

/**
 * Мс на проход [pass]: прикидка по [passes] проходам, прогрев ~3 × [KOTLIN_TIMING_MS], затем три замера по
 * ~[KOTLIN_TIMING_MS] мс (число проходов чётное — туда и обратно поровну); берётся средний из трёх.
 */
private inline fun timeMedian(passes: Int, pass: (Int) -> Unit): Double {
    var t = System.nanoTime()
    repeat(passes) { pass(it) }
    val estimate = (System.nanoTime() - t) / 1e6 / passes
    val reps = (KOTLIN_TIMING_MS / maxOf(estimate, 1e-3)).toInt().coerceIn(passes, 1_000_000) and 1.inv()
    repeat(reps * 3) { pass(it) }
    val samples = DoubleArray(3)
    for (s in 0 until 3) {
        t = System.nanoTime()
        repeat(reps) { pass(it) }
        samples[s] = (System.nanoTime() - t) / 1e6 / reps
    }
    samples.sort()
    return samples[1]
}

/** Сколько миллисекунд идёт каждый замер Kotlin. */
private const val KOTLIN_TIMING_MS = 150.0

/** Два прохода с одних и тех же положений дают побитово одно и то же (положения потом — как после [b]). */
private fun sameResult(st: BodyState, a: () -> Unit, b: () -> Unit): Boolean {
    val n = st.n
    val x0 = st.px.copyOf(n); val y0 = st.py.copyOf(n)
    a()
    val ax = st.px.copyOf(n); val ay = st.py.copyOf(n)
    x0.copyInto(st.px); y0.copyInto(st.py)
    b()
    for (i in 0 until n) if (!sameBits(ax[i], st.px[i]) || !sameBits(ay[i], st.py[i])) return false
    return true
}

/**
 * Время карты. Проход на малом мире — десятки микросекунд, и 20 проходов (меньше миллисекунды) карта отрабатывает, не
 * успев поднять частоту: 26.11 на 20k так вышел выброс 0.127 мс среди 0.026–0.037. Поэтому прогрев и каждый замер — по
 * [GPU_TIMING_MS] мс подряд, замеров три, берётся средний (медиана).
 */
private fun gpuTimes(st: BodyState, gpu: CudaLinkPass, passes: Int, threads: Int, label: String) {
    gpu.timed(passes, false, threads) // первый запуск
    val estimate = gpu.timed(passes, false, threads)
    val reps = (GPU_TIMING_MS / maxOf(estimate, 1e-3)).toInt().coerceIn(passes, 100_000) and 1.inv() // чётное: туда и обратно поровну
    gpu.timed(reps, false, threads) // прогрев частоты карты
    val samples = DoubleArray(3) { gpu.timed(reps, false, threads) }
    samples.sort()
    val kernel = samples[1]
    val px = FloatArray(st.n); val py = FloatArray(st.n)
    gpu.readPositions(px, py)
    val copies = maxOf(passes, 50)
    val t = System.nanoTime()
    repeat(copies) { p ->
        gpu.writePositions(px, py)
        gpu.run(p % 2 == 1, threads)
        gpu.readPositions(px, py)
    }
    val withCopies = (System.nanoTime() - t) / 1e6 / copies
    println("CUDA_LINKS карта%s: ядро %.4f мс на проход (медиана трёх по %d, разброс %.4f–%.4f); с перекладкой x и y туда и обратно %.3f мс (%d байт за проход)"
        .format(if (label.isEmpty()) "" else " ($label)", kernel, reps, samples[0], samples[2], withCopies, 16L * st.n))
}

/** Сколько миллисекунд идёт каждый замер карты. */
private const val GPU_TIMING_MS = 100.0

/**
 * Крайние входы в живом мире: у каждой 97-й связи блока — совпавшие концы (длина 0), у каждой 89-й — неподвижная пара
 * (w = 0), у каждой 83-й — денормали в положениях и массе, у каждой 79-й — −0. Затем по проходу в обе стороны.
 */
private fun edgeCheck(st: BodyState, h: Float, gpu: CudaLinkPass): Boolean {
    val e0 = st.exportLinkPass(h)
    for ((k, c) in e0.linkOf.withIndex()) {
        val i = st.conA[c]; val j = st.conB[c]
        when {
            k % 97 == 0 -> { st.px[j] = st.px[i]; st.py[j] = st.py[i] }
            k % 89 == 0 -> { st.invMass[i] = 0.0f; st.invMass[j] = 0.0f }
            k % 83 == 0 -> { st.px[i] = Float.MIN_VALUE * 7; st.px[j] = Float.MIN_VALUE * 3; st.invMass[i] = 1e-39f }
            k % 79 == 0 -> { st.px[i] = -0.0f; st.py[i] = -0.0f }
        }
    }
    gpu.upload(st.exportLinkPass(h))
    var ok = true
    for (back in listOf(false, true)) {
        st.sweepBackwards = back
        st.linkPassCpu(h)
        gpu.run(back)
        val gx = FloatArray(st.n); val gy = FloatArray(st.n)
        gpu.readPositions(gx, gy)
        var bad = 0
        for (i in 0 until st.n) if (!sameBits(gx[i], st.px[i]) || !sameBits(gy[i], st.py[i])) bad++
        if (bad > 0) { ok = false; println("CUDA_LINKS крайние входы (${if (back) "назад" else "вперёд"}): РАСХОЖДЕНИЙ $bad") }
    }
    if (ok) println("CUDA_LINKS крайние входы: длина 0, w = 0, денормали, −0 — побитово в обе стороны")
    return ok
}

/**
 * Ветви закона связи клеток, которых «дыхание» 0.85…1 не задевает: расслабленная мышца (множитель клетки больше 1: с
 * волокном — мягче только вдоль него), растяжение сверх LINK_MAX_STRETCH с пределом длины и связь контура без него,
 * мягкость клеток (softnessOn — второй вариант ядра). Множители и длины покоя правятся прямо в мире, поэтому проверка
 * идёт после замеров.
 */
private fun lawCheck(st: BodyState, h: Float, gpu: CudaLinkPass, passes: Int, solver: (Boolean) -> Unit): Boolean {
    val e0 = st.exportLinkPass(h)
    var relaxed = 0; var flipped = 0
    for ((k, c) in e0.linkOf.withIndex()) {
        if (k % 3 == 0) { st.conCellScale[c] = 1.0f + 0.09f * (k % 7); if (k % 7 != 0) relaxed++ } // 1…1.54: расслабление до 1 и сверх
        if (k % 13 == 0) st.conRest[c] *= 0.9f // растянута сверх LINK_MAX_STRETCH: предел длины
        if (k % 11 == 0 && c < st.conBoundary.size) { st.conBoundary[c] = !st.conBoundary[c]; flipped++ }
    }
    var ok = true
    for (soft in listOf(false, true)) {
        if (soft) {
            if (st.conSoftness.size < st.conCount) st.conSoftness = FloatArray(st.conCount)
            for (c in 0 until st.conCount) st.conSoftness[c] = 0.5f + (c % 9) * 0.125f
        }
        val wasSoft = st.softnessOn
        st.softnessOn = soft || wasSoft
        val e = st.exportLinkPass(h)
        gpu.upload(e)
        val label = "закон: расслаблено $relaxed связей, контур переставлен у $flipped, вариант ${KIND_NAMES[e.kind]}"
        if (!bitCheck(st, gpu, passes, false, gpu.autoThreads, label, solver)) ok = false
        if (gpu.errors() != 0) { ok = false; println("CUDA_LINKS флаги ядра ${gpu.errors()}") }
    }
    return ok
}

/** Имена вариантов ядра связей по LinkPassExport.KIND_*. */
private val KIND_NAMES = arrayOf("plain", "scaled", "soft", "cells", "softCells")

/** Запас между телами, единиц игры — как у genomeBench. */
private const val MARGIN = 30.0

/** Тиков на вдох и выдох — как у genomeBench. */
private const val BREATH_TICKS = 20
