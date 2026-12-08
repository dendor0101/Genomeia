package io.github.some_example_name.physics.lab.bench

import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.RustDigest
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.lab.stands.StandBody
import io.github.some_example_name.physics.lab.stands.StandWorld
import java.util.Locale
import kotlin.math.sqrt

/**
 * KOTLIN ПРОТИВ RUST НА ТЕЛАХ ИГРОКОВ (docs/RUST_PORT.md, веха 7): та же сцена, что у genomeBench способом `one` — толпа
 * настоящих геномов, мышцы «дышат», тела не встречаются, сон выключен, — в настройке игры: Kotlin и Rust с одним
 * числом воркеров, острова у каждого по своему замеру (ISLANDS=auto; выбор у каждого свой, биты от него не зависят).
 *
 * Мир Rust — двойник мира стенда (тень, `-Dgenomeia.physics.rust=shadow`): все входы тика (мышцы, кости) доходят до
 * обоих миров методами PhysicsWorld, а шагают они раздельно (`rustTwinSeparateStep`), каждый под своим таймером. Порядок
 * шагов чередуется по тикам (Kotlin, Rust / Rust, Kotlin — A B B A): дрейф частоты и нагрев ложатся на обоих поровну.
 * В таймер Kotlin входит только шаг мира (StandWorld.lastStepNanos), у Rust — один вызов JNI worldStep.
 *
 * Замер имеет смысл, только если Rust посчитал ту же физику: каждые 30 тиков и в конце отпечатки состояния сверяются
 * (RustDigest; при островах Kotlin — без кэша широкой фазы и списка касаний подшага), расхождение останавливает стенд.
 *
 * ОДИН МИР В ПРОЦЕССЕ (седьмой аргумент `kotlin` или `rust`): шагает только он, второго пула воркеров в процессе нет.
 * Два пула в одном процессе мешают друг другу на телефоне с разными ядрами: спящие воркеры одного просыпаются раз в
 * 2 мс, пока считает другой, — на S24 Ultra 27.11 хвосты тика на воркерах были у обоих (p95 втрое выше медианы), а в
 * один поток их не было. В игре пул один, поэтому для воркеров на таком телефоне честнее отдельные процессы порядком
 * K R R K. Сцена и входы те же (номер тика стенд не двигает), отпечатки в этом режиме не сверяются — сверка в `both`.
 *
 * Запуск: gradlew :physics-lab:rustGenomeBench -Pcells=20000 -Pworkers=8 -Pwarm=60 -Pmeasure=120 [-PmaxBody=6000]
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 20_000
    val workers = args.getOrNull(1)?.toIntOrNull() ?: 8
    val warm = args.getOrNull(2)?.toIntOrNull() ?: 60
    val measure = (args.getOrNull(3)?.toIntOrNull() ?: 120).coerceAtLeast(2)
    val maxBody = args.getOrNull(4)?.toIntOrNull() ?: 6000
    val minBody = args.getOrNull(5)?.toIntOrNull() ?: 20
    val only = args.getOrNull(6) ?: "both"
    require(only == "both" || only == "kotlin" || only == "rust") { "режим: both, kotlin или rust, а не $only" }
    // Двойник на Rust заводится каждому миру физики — до первого обращения к RustShadow; без Rust — не заводится.
    if (only != "kotlin") System.setProperty("genomeia.physics.rust", "shadow")

    val picked = pickBodies(cells, minBody, maxBody)
    require(picked.isNotEmpty()) { "нет тел от $minBody до $maxBody клеток" }
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    val shapes = picked.map { GenomeBodies.shape(it.slug) }
    val halfW = DoubleArray(shapes.size) { k -> shapes[k].lx.maxOf { kotlin.math.abs(it) } + MARGIN / 2 }
    val halfH = DoubleArray(shapes.size) { k -> shapes[k].ly.maxOf { kotlin.math.abs(it) } + MARGIN / 2 }
    val rowWidth = sqrt(shapes.indices.sumOf { 4 * halfW[it] * halfH[it] })
    val x = DoubleArray(shapes.size); val y = DoubleArray(shapes.size)
    run {
        var cx = 0.0; var cy = 0.0; var rowH = 0.0
        for (k in shapes.indices) {
            if (cx > 0.0 && cx + 2 * halfW[k] > rowWidth) { cx = 0.0; cy += rowH; rowH = 0.0 }
            x[k] = cx + halfW[k]; y[k] = cy + halfH[k]
            cx += 2 * halfW[k]; if (2 * halfH[k] > rowH) rowH = 2 * halfH[k]
        }
        val mx = (x.min() + x.max()) / 2; val my = (y.min() + y.max()) / 2
        for (k in shapes.indices) { x[k] -= mx; y[k] -= my }
    }
    val stand = StandWorld(pool).also { it.noSleep() }
    val bodies = ArrayList<StandBody>()
    for (k in shapes.indices) bodies.add(stand.body(shapes[k], x[k], y[k]))
    val world = stand.world
    val rust = world.rustTwin
    if (only != "kotlin") checkNotNull(rust) { "у мира нет двойника на Rust: библиотеки нет или тень не включилась" }
    world.rustTwinSeparateStep = true
    val state = world.state
    // Только Rust: пул Kotlin больше не нужен (мир Kotlin не шагает) — его потоки не должны просыпаться рядом с Rust.
    if (only == "rust") pool?.shutdown()

    fun check(label: String) {
        if (only != "both") return
        val diff = RustDigest.firstDifference(RustDigest.of(state), rust!!.digest(), RustDigest.ignoredFor(state))
        check(diff == null) { "Rust разошёлся с Kotlin ($label): $diff" }
    }
    check("после сборки")

    val kt = DoubleArray(measure); val rt = DoubleArray(measure)
    // Острова каждый выбирает по своему замеру (ISLANDS=auto): в скольких тиках замера они были и сколько их за тик.
    var islandTicks = 0; var islandSum = 0L
    var rustIslandTicks = 0; var rustIslandSum = 0L
    // Части шага Rust (операция 162, как у RustEventCostBench): стадии 0–7 и части касаний 9–15 — суммы за замер.
    val partOn = rust != null && rust.stepPartNs(0) >= 0
    val partSums = LongArray(16)
    for (tick in 0 until warm + measure) {
        for (k in shapes.indices) {
            if (shapes[k].muscleGroups == 0) continue
            val phase = 2 * Math.PI * tick / BREATH_TICKS + 0.7 * k
            stand.muscles(bodies[k], (0.925 + 0.075 * StrictMath.cos(phase)).toFloat())
        }
        var kNs = 0L; var rNs = 0L
        fun stepK() { stand.step(); kNs = stand.lastStepNanos }
        fun stepR() { val r = rust!!; r.syncParams(state); val t0 = System.nanoTime(); r.step(DT); rNs = System.nanoTime() - t0 }
        when (only) {
            "kotlin" -> stepK()
            "rust" -> stepR()
            else -> if (tick % 2 == 0) { stepK(); stepR() } else { stepR(); stepK() }
        }
        if (tick >= warm) {
            kt[tick - warm] = kNs / 1e6; rt[tick - warm] = rNs / 1e6
            if (state.islandsLastTick > 0) { islandTicks++; islandSum += state.islandsLastTick }
            val ri = rust?.islandsLastTick ?: 0
            if (ri > 0) { rustIslandTicks++; rustIslandSum += ri }
            if (partOn && only != "kotlin") for (k in partSums.indices) if (k != 8) partSums[k] += rust!!.stepPartNs(k)
        }
        if (tick % 30 == 29) check("тик ${tick + 1}")
    }
    check("в конце")

    fun stats(a: DoubleArray): String {
        val s = a.sorted()
        return "мс/тик=%.2f медиана=%.2f p95=%.2f мин=%.2f".format(a.average(), s[a.size / 2], s[((a.size - 1) * 0.95).toInt()], s[0])
    }
    val total = shapes.sumOf { it.count }
    println("RUST_GENOME тел=${shapes.size} клеток=$total частиц=${state.n} подшагов=$SUBSTEPS воркеров=$workers " +
        "прогрев=$warm замер=$measure режим=$only" +
        (if (only != "rust") " тиков_с_островами_Kotlin=$islandTicks/$measure" +
            (if (islandTicks > 0) " (островов за такой тик %.1f)".format(islandSum.toDouble() / islandTicks) else "")
        else "") +
        (if (only != "kotlin") " тиков_с_островами_Rust=$rustIslandTicks/$measure" +
            (if (rustIslandTicks > 0) " (%.1f, откатов за всё время ${rust!!.islandAborts})".format(
                rustIslandSum.toDouble() / rustIslandTicks) else "")
        else ""))
    if (only != "rust") println("RUST_GENOME Kotlin ${stats(kt)}")
    if (only != "kotlin") println("RUST_GENOME Rust   ${stats(rt)}")
    if (partOn && only != "kotlin") {
        val names = arrayOf("мышцы и множители", "начало тика", "острова", "блоки", "касания", "прочее подшагов",
            "после подшагов", "рамка", "", "prepare", "из него широкая фаза", "сон", "импульс касаний", "кости", "решение",
            "гибель, пробой и контур")
        println("RUST_GENOME_PARTS мс/тик: " + partSums.indices.filter { it != 8 }
            .joinToString("; ") { "${names[it]} %.3f".format(partSums[it] / 1e6 / measure) })
    }
    if (only == "both") println(("RUST_GENOME Kotlin/Rust по среднему %.2f, по медиане %.2f; отпечатки совпали (каждые " +
        "30 тиков и в конце)").format(kt.average() / rt.average(), kt.sorted()[measure / 2] / rt.sorted()[measure / 2]))
    else println("RUST_GENOME один мир в процессе ($only): отпечатки не сверялись — сверка в режиме both")
}

/** Запас между телами, единиц игры (как у genomeBench). */
private const val MARGIN = 30.0

/** Тиков на вдох и выдох (как у genomeBench). */
private const val BREATH_TICKS = 20
