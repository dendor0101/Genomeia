package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.lab.stands.StandBody
import io.github.some_example_name.physics.lab.stands.StandWorld
import java.util.concurrent.Executors
import java.util.concurrent.Future

/*
 * Часть 12 (этап 4, CUDA_PORT.md): много независимых миров на карте ОДНИМ запуском — существа отбора упакованы в мир
 * физики, каждое на своём месте (сеткой, далеко друг от друга: касаний между ними нет), и мир шагает устройством тика
 * (CudaTickDevice) — один граф на всех, цена запусков делится на число существ. Рядом — одиночные миры Kotlin: в каждом
 * одно существо на том же месте. Каждый тик каждое существо упакованного мира сверяется со своим одиночным миром по
 * частицам (x, y, vx, vy побитово).
 *
 * Шарды (-Dcuda.packedShards=K): существа в K упакованных мирах — по крупности клеток (у мира одна ячейка широкой фазы
 * на всех, по самой крупной клетке, и у мелкоклеточных существ в окрестность ячейки набивается в разы больше клеток), каждый
 * мир — своим устройством в своём потоке (CudaWorlds): событие стоит заливки и досчёта Kotlin только своего мира, графы
 * миров идут на карте вперемешку.
 *
 * Почему существа в одном мире не влияют друг на друга: касаний нет (далеко), учёт импульса, среда и сон — по организму,
 * суммы «кусками» режутся по организму (PassChunks: организм больше куска — от своего начала, меньший — целиком в одном
 * куске), обход связей — по блокам тела, порядок касаний — по номерам частиц (сдвиг их не меняет). Это и проверяется.
 */

/** Тиков упакованных миров на сверку. */
private const val PACKED_TICKS = 40
private const val PACKED_WARM = 3
private const val PACKED_STROKE = 24

/**
 * Сверка и замер упакованных миров на [counts] существ (-Dcuda.packed=8,64 — свои числа) в [shards] мирах
 * (-Dcuda.packedShards=4,8 — несколько вариантов подряд).
 */
internal fun packedWorldsCheck(
    counts: IntArray = System.getProperty("cuda.packed")?.split(',')?.map { it.trim().toInt() }?.toIntArray() ?: intArrayOf(8, 64, 256),
    shards: IntArray = System.getProperty("cuda.packedShards")?.split(',')?.map { it.trim().toInt() }?.toIntArray() ?: intArrayOf(1),
): Boolean {
    for (count in counts) for (k in shards) if (!packedWorlds(count, minOf(k, count))) return false
    return true
}

private fun packedWorlds(count: Int, shards: Int): Boolean {
    val pool0 = GenomeBodies.entries.filter { it.cells in 80..2000 }.shuffled(java.util.Random(20261130L))
    val entries = List(count) { pool0[it % pool0.size] }
    val shapes = entries.map { GenomeBodies.shape(it.slug) }
    // Места — сеткой со стороной в самое большое тело и запасом: тела не дотянутся друг до друга. Середины мест — на
    // полуцелых шагах, не на осях мира: у симметричного тела на оси клетки хребта стоят ровно на y = 0 (или x = 0), и DDA
    // широкой фазы у такой клетки может идти до 4096 ячеек (находка куска 5и, CUDA_PORT.md: биты те же, цена — у Kotlin
    // и карты). Одиночный мир сверки стоит на том же месте, так что выбор места — дело слоя отбора, а не физики.
    val cell = shapes.maxOf { 2 * it.halfWidth } + 20.0
    val side = kotlin.math.ceil(kotlin.math.sqrt(count.toDouble())).toInt()
    fun place(k: Int) = ((k % side) - side / 2 + 0.5) * cell to ((k / side) - side / 2 + 0.5) * cell
    // Существа по мирам: один мир — все; шарды — подряд по крупности клеток.
    val shardOf = IntArray(count)
    if (shards > 1) {
        val order = shapes.indices.sortedBy { shapes[it].r.max() }
        val per = (count + shards - 1) / shards
        for ((rank, k) in order.withIndex()) shardOf[k] = rank / per
    }
    // Один мир — с воркерами (процессору остаются входы тика, приём итога, конец тика и события; биты от воркеров не
    // зависят); шарды — без воркеров: их тики идут каждый в своём потоке (CudaWorlds), общий пул из многих потоков не зовут.
    val worlds = List(shards) { StandWorld(if (shards == 1) PhysicsWorkers.shared(8) else null).also { it.noSleep() } }
    val packedBodies = shapes.indices.map { k -> val (x, y) = place(k); worlds[shardOf[k]].body(shapes[k], x, y) }
    val members = List(shards) { s -> shapes.indices.filter { shardOf[it] == s } }
    val solo = shapes.indices.map { k ->
        val w = StandWorld(null).also { it.noSleep() }
        val (x, y) = place(k)
        w to w.body(shapes[k], x, y)
    }
    fun stroke(w: StandWorld, b: StandBody, k: Int, t: Int) {
        if (b.shape.muscleGroups == 0) return
        w.muscles(b, (0.85 + 0.15 * StrictMath.sin(2 * Math.PI * t / PACKED_STROKE + 0.9 * k)).toFloat())
    }
    val single = if (shards == 1) CudaTickDevice().also { worlds[0].world.tickDevice = it } else null
    val many = if (shards > 1) CudaWorlds(worlds.map { it.world }) else null
    fun device(s: Int): CudaTickDevice = single ?: many!!.device(s)
    val threads = Executors.newFixedThreadPool(8) { r -> Thread(r, "solo-world").apply { isDaemon = true } }
    var gpuNs = 0L; var cpuNs = 0L; var timed = 0
    try {
        for (t in 0 until PACKED_TICKS) {
            if (t == PACKED_WARM) for (s in 0 until shards) device(s).resetTimes()
            val t0 = System.nanoTime()
            if (many == null) {
                for (k in shapes.indices) stroke(worlds[0], packedBodies[k], k, t)
                worlds[0].step()
            } else many.step { s -> val w = worlds[s]; for (k in members[s]) stroke(w, packedBodies[k], k, t); w.step() }
            val t1 = System.nanoTime()
            val futures = ArrayList<Future<*>>(count)
            for (k in solo.indices) futures.add(threads.submit { val (w, b) = solo[k]; stroke(w, b, k, t); w.step() })
            for (f in futures) f.get()
            val t2 = System.nanoTime()
            if (t >= PACKED_WARM) { gpuNs += t1 - t0; cpuNs += t2 - t1; timed++ }
            for (k in shapes.indices) {
                val a = worlds[shardOf[k]].world.state
                val pb = packedBodies[k]; val (w, sb) = solo[k]; val s = w.world.state
                for (q in 0 until pb.count) {
                    val i = pb.particle(q); val j = sb.particle(q)
                    if (a.px[i].toRawBits() != s.px[j].toRawBits() || a.py[i].toRawBits() != s.py[j].toRawBits() ||
                        a.vx[i].toRawBits() != s.vx[j].toRawBits() || a.vy[i].toRawBits() != s.vy[j].toRawBits()) {
                        println("CUDA_SUBSTEP упакованные миры ($count существ в $shards), тик ${t + 1}, существо $k " +
                            "(${entries[k].slug}), клетка $q: на карте (${a.px[i]}, ${a.py[i]}; ${a.vx[i]}, ${a.vy[i]}), одно в " +
                            "своём мире (${s.px[j]}, ${s.py[j]}; ${s.vx[j]}, ${s.vy[j]}); ${device(shardOf[k]).report()}")
                        return false
                    }
                }
            }
        }
    } finally {
        if (single != null) { worlds[0].world.tickDevice = null; single.close() }
        many?.close()
        threads.shutdown()
    }
    val particles = worlds.sumOf { it.world.state.n }
    val onCard = (0 until shards).sumOf { device(it).deviceTicks }
    val mid = (0 until shards).sumOf { device(it).midTicks }
    val dropped = (0 until shards).sumOf { device(it).dropped }
    val uploads = (0 until shards).sumOf { device(it).uploads }
    println(("CUDA_SUBSTEP упакованные миры: $count существ в $shards мир(ах) на карте (частиц $particles), $PACKED_TICKS тиков: " +
        "тиков миров на карте $onCard, с событием посреди тика $mid, отброшено $dropped, заливок $uploads — каждое существо " +
        "побитово со своим одиночным миром Kotlin каждый тик; тик всех существ: карта %.2f мс, Kotlin — одиночные миры по 8 " +
        "потокам %.2f мс").format(gpuNs / 1e6 / timed, cpuNs / 1e6 / timed))
    if (single != null) println("  устройство: ${single.timeReport()}")
    else for (s in 0 until shards) println("  мир $s (${members[s].size} существ, частиц ${worlds[s].world.state.n}): ${device(s).timeReport()}")
    // -Dcuda.packedProfile=1 — цена тика упакованного мира по ядрам (замер, без сверки; один мир).
    if (single != null && System.getProperty("cuda.packedProfile") == "1") {
        val ptx = CudaDriver::class.java.getResource("/cuda/substep.ptx")!!.readText()
        CudaDriver.open().use { cu ->
            cu.usePrimaryContext(cu.device(0))
            CudaSubstep(cu, ptx).use { gpu -> chainProfile(worlds[0], gpu, DT / SUBSTEPS, 5, "упакованные миры, $count существ") }
        }
    }
    return onCard > 0
}
