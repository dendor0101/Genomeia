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
 * Часть 12 (этап 4, docs/CUDA_PORT.md): много независимых миров на карте ОДНИМ запуском — существа отбора упакованы в мир
 * физики, каждое на своём месте (сеткой, далеко друг от друга: касаний между ними нет), и мир шагает устройством тика
 * (CudaTickDevice) — один граф на всех, цена запусков делится на число существ.
 *
 * Шарды (-Dcuda.packedShards=K): существа в K упакованных мирах — по крупности клеток (у мира одна ячейка широкой фазы
 * на всех, по самой крупной клетке, и у мелкоклеточных существ в окрестность ячейки набивается в разы больше клеток), каждый
 * мир — своим устройством в своём потоке (CudaWorlds): событие стоит заливки и досчёта Kotlin только своего мира, графы
 * миров идут на карте вперемешку.
 *
 * СВЕРКА. Главная — каждый упакованный мир с его двойником на Kotlin (тот же мир, те же входы) каждый тик по всем частицам
 * (x, y, prevX, prevY, vx, vy побитово). Двойник — без островов (ISLANDS=0): устройство тика повторяет solveTick всего
 * мира, а острова Kotlin на тике с событием дают другие биты (находка 28.11, docs/CUDA_PORT.md: «весь мир» против островов).
 * Вторая — каждое существо с его одиночным миром Kotlin (одно существо на том же месте): совпадает, пока у соседей по миру
 * нет событий; после разрыва у соседа Kotlin «весь мир» (и карта с ним) сдвигает и других — это считается и печатается,
 * но сверку не роняет.
 */

/** Тиков упакованных миров на сверку. */
private const val PACKED_TICKS = 40
private const val PACKED_WARM = 3
private const val PACKED_STROKE = 24

/**
 * Сверка и замер упакованных миров на [counts] существ (-Dcuda.packed=8,64 — свои числа) в [shards] мирах
 * (-Dcuda.packedShards=4,8 — несколько вариантов подряд). -Dcuda.packedOnly=S — только существа шарда S (остальные миры
 * пустые), для разбора.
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
    // широкой фазы у такой клетки может идти до 4096 ячеек (находка куска 5и, docs/CUDA_PORT.md: биты те же, цена — у Kotlin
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
    val only = System.getProperty("cuda.packedOnly")?.toIntOrNull()
    val live = shapes.indices.filter { only == null || shardOf[it] == only }
    // Один мир — с воркерами (процессору остаются входы тика, приём итога, конец тика и события; биты от воркеров не
    // зависят); шарды — без воркеров: их тики идут каждый в своём потоке (CudaWorlds), общий пул из многих потоков не зовут.
    val worlds = List(shards) { StandWorld(if (shards == 1) PhysicsWorkers.shared(8) else null).also { it.noSleep() } }
    val twins = List(shards) { StandWorld(null, execution = mapOf("ISLANDS" to "0")).also { it.noSleep() } }
    val packedBodies = arrayOfNulls<StandBody>(count)
    val twinBodies = arrayOfNulls<StandBody>(count)
    for (k in live) {
        val (x, y) = place(k)
        packedBodies[k] = worlds[shardOf[k]].body(shapes[k], x, y)
        twinBodies[k] = twins[shardOf[k]].body(shapes[k], x, y)
    }
    val members = List(shards) { s -> live.filter { shardOf[it] == s } }
    val solo = arrayOfNulls<Pair<StandWorld, StandBody>>(count)
    for (k in live) {
        val w = StandWorld(null).also { it.noSleep() }
        val (x, y) = place(k)
        solo[k] = w to w.body(shapes[k], x, y)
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
    // Журнал событий карты по мирам: тик, мир, подшаг продолжения Kotlin; отброшенные тики.
    val events = StringBuilder()
    val midBefore = LongArray(shards); val dropBefore = LongArray(shards)
    // Существа, разошедшиеся со своим одиночным миром: тик первого расхождения (0 — не разошлось).
    val apart = IntArray(count)
    try {
        for (t in 0 until PACKED_TICKS) {
            if (t == PACKED_WARM) for (s in 0 until shards) device(s).resetTimes()
            val t0 = System.nanoTime()
            if (many != null) many.step { s -> val w = worlds[s]; for (k in members[s]) stroke(w, packedBodies[k]!!, k, t); w.step() }
            else { val w = worlds[0]; for (k in members[0]) stroke(w, packedBodies[k]!!, k, t); w.step() }
            val t1 = System.nanoTime()
            val futures = ArrayList<Future<*>>(count)
            for (k in live) futures.add(threads.submit { val (w, b) = solo[k]!!; stroke(w, b, k, t); w.step() })
            for (f in futures) f.get()
            val t2 = System.nanoTime()
            if (t >= PACKED_WARM) { gpuNs += t1 - t0; cpuNs += t2 - t1; timed++ }
            val twinSteps = (0 until shards).filter { members[it].isNotEmpty() }.map { s ->
                threads.submit { val tw = twins[s]; for (k in members[s]) stroke(tw, twinBodies[k]!!, k, t); tw.step() }
            }
            for (f in twinSteps) f.get()
            for (s in 0 until shards) {
                val d = device(s)
                if (d.midTicks != midBefore[s]) events.append(" тик ${t + 1} мир $s: посреди тика с подшага ${d.lastMidStep};")
                if (d.dropped != dropBefore[s]) events.append(" тик ${t + 1} мир $s: отброшен (${d.lastDrop});")
                midBefore[s] = d.midTicks; dropBefore[s] = d.dropped
            }
            // Главная сверка: мир карты против двойника Kotlin, все частицы.
            for (s in 0 until shards) {
                if (members[s].isEmpty()) continue
                val a = worlds[s].world.state; val b = twins[s].world.state
                val i = if (a.n != b.n) 0 else (0 until a.n).firstOrNull { q ->
                    a.px[q].toRawBits() != b.px[q].toRawBits() || a.py[q].toRawBits() != b.py[q].toRawBits() ||
                        a.prevX[q].toRawBits() != b.prevX[q].toRawBits() || a.prevY[q].toRawBits() != b.prevY[q].toRawBits() ||
                        a.vx[q].toRawBits() != b.vx[q].toRawBits() || a.vy[q].toRawBits() != b.vy[q].toRawBits()
                } ?: continue
                println("CUDA_SUBSTEP упакованные миры ($count существ в $shards), тик ${t + 1}, мир $s, частица $i: карта и " +
                    "двойник Kotlin разошлись (частиц ${a.n} и ${b.n}); ${d(s, ::device)}; события:$events")
                whereDiffers(a, b)
                return false
            }
            // Вторая: существа против одиночных миров — счёт.
            for (k in live) {
                if (apart[k] != 0) continue
                val a = worlds[shardOf[k]].world.state
                val pb = packedBodies[k]!!; val (w, sb) = solo[k]!!; val s = w.world.state
                for (q in 0 until pb.count) {
                    val i = pb.particle(q); val j = sb.particle(q)
                    if (a.px[i].toRawBits() != s.px[j].toRawBits() || a.py[i].toRawBits() != s.py[j].toRawBits() ||
                        a.vx[i].toRawBits() != s.vx[j].toRawBits() || a.vy[i].toRawBits() != s.vy[j].toRawBits()) { apart[k] = t + 1; break }
                }
            }
        }
        // СВОБОДНЫЙ ХОД (шарды): ещё PACKED_TICKS тиков, каждый мир — свои тики в своём потоке, не дожидаясь других (так
        // шагает отбор: событие держит только свой мир). Время — от начала до конца всех миров; Kotlin — одиночные миры
        // так же, свои тики каждый, на 8 потоках. Сверка — хэш физики каждого мира каждый тик против двойника.
        if (many != null) {
            val ticks = PACKED_TICKS
            val cardHash = Array(shards) { LongArray(ticks) }
            val mid0 = (0 until shards).sumOf { device(it).midTicks }
            val f0 = System.nanoTime()
            many.runEach(ticks) { s, i ->
                if (members[s].isNotEmpty()) {
                    val w = worlds[s]
                    for (k in members[s]) stroke(w, packedBodies[k]!!, k, PACKED_TICKS + i)
                    w.step()
                    val st = w.world.state
                    cardHash[s][i] = CudaTick.physicsHash(st.px, st.py, st.vx, st.vy, st.n)
                }
            }
            val f1 = System.nanoTime()
            val soloRuns = live.map { k ->
                threads.submit { val (w, b) = solo[k]!!; for (i in 0 until ticks) { stroke(w, b, k, PACKED_TICKS + i); w.step() } }
            }
            for (f in soloRuns) f.get()
            val f2 = System.nanoTime()
            val twinHash = Array(shards) { LongArray(ticks) }
            val twinRuns = (0 until shards).filter { members[it].isNotEmpty() }.map { s ->
                threads.submit {
                    val tw = twins[s]
                    for (i in 0 until ticks) {
                        for (k in members[s]) stroke(tw, twinBodies[k]!!, k, PACKED_TICKS + i)
                        tw.step()
                        val st = tw.world.state
                        twinHash[s][i] = CudaTick.physicsHash(st.px, st.py, st.vx, st.vy, st.n)
                    }
                }
            }
            for (f in twinRuns) f.get()
            for (s in 0 until shards) for (i in 0 until ticks) if (members[s].isNotEmpty() && cardHash[s][i] != twinHash[s][i]) {
                println("CUDA_SUBSTEP упакованные миры свободным ходом ($count существ в $shards): мир $s, тик ${PACKED_TICKS + i + 1} — " +
                    "хэш карты и двойника Kotlin разошёлся; ${device(s).report()}")
                return false
            }
            val mids = (0 until shards).sumOf { device(it).midTicks } - mid0
            println(("CUDA_SUBSTEP свободный ход: ${live.size} существ в $shards мир(ах), ещё $ticks тиков — каждый мир побитово " +
                "(хэш каждого тика) со своим двойником Kotlin; событий посреди тика $mids; тик всех существ в среднем: карта %.2f мс, " +
                "Kotlin — одиночные миры, свои тики каждый, на 8 потоках %.2f мс").format((f1 - f0) / 1e6 / ticks, (f2 - f1) / 1e6 / ticks))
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
    val apartList = live.filter { apart[it] != 0 }
    println(("CUDA_SUBSTEP упакованные миры: ${live.size} существ в $shards мир(ах) на карте (частиц $particles), $PACKED_TICKS тиков: " +
        "тиков миров на карте $onCard, с событием посреди тика $mid, отброшено $dropped, заливок $uploads — каждый мир побитово " +
        "со своим двойником Kotlin (без островов) каждый тик; со своим одиночным миром разошлось существ ${apartList.size}" +
        (if (apartList.isEmpty()) "" else " (первое — тик ${apartList.minOf { apart[it] }}; события:$events)") +
        "; тик всех существ: карта %.2f мс, Kotlin — одиночные миры по 8 потокам %.2f мс").format(gpuNs / 1e6 / timed, cpuNs / 1e6 / timed))
    if (single != null) println("  устройство: ${single.timeReport()}")
    else for (s in 0 until shards) if (members[s].isNotEmpty())
        println("  мир $s (${members[s].size} существ, частиц ${worlds[s].world.state.n}): ${device(s).timeReport()}")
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

private fun d(s: Int, device: (Int) -> CudaTickDevice): String = device(s).report()
