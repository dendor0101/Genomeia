package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import java.util.Locale
import kotlin.system.exitProcess

/**
 * ЦЕНА СОБЫТИЙ МИРА НА КАРТЕ (задание автора 29.11: «все события на карте — инкрементально и локально», docs/CUDA_PORT.md).
 *
 * Мир тел геномов (как у chainTime: -Pcells=1000000) шагает устройством тика CudaTickDevice. По кругу, в постоянном
 * порядке, как EventCostBench у Kotlin: гибель клетки, разрыв связи, рождение клетки (растущее тело справа от мира),
 * свободная частица (добавить и убрать), новое тело (взрослое, на свободном месте справа), удаление тела мира, уплотнение.
 * У события две цены: сам вызов (Kotlin) и шаг после него (заливка на карту, тик карты, приём итога, конец тика у
 * процессора) против шага без событий. Шаг после события — по частям устройства (partsNs). Сборка мира — тоже замер
 * (docs/CUDA_PORT.md, «Находка вне задачи»: 1 млн частиц строился 22–24 минуты).
 *
 * Запуск: CudaEventBench [клеток=1000000] [наибольшее тело=1000] [кругов=8] [воркеров=8]. Мир на миллион — под сторожем
 * памяти (-Xmx30g). Первый круг — прогрев, в итог не идёт.
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val cells = args.getOrNull(0)?.toIntOrNull() ?: 1_000_000
    val maxBody = args.getOrNull(1)?.toIntOrNull() ?: 1000
    val rounds = (args.getOrNull(2)?.toIntOrNull() ?: 8).coerceAtLeast(2)
    val workers = args.getOrNull(3)?.toIntOrNull() ?: 8
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    // Время — только для замера, на ход мира не влияет.
    val tBuild = System.nanoTime()
    val (sw, bodies) = genomeWorld(cells, maxBody, pool)
    val buildS = (System.nanoTime() - tBuild) / 1e9
    val world = sw.world; val st = world.state
    println("EVENT_CUDA мир: частиц ${st.n}, тел ${bodies.size}, сборка %.1f с (%d воркеров)".format(buildS, workers))

    // Растущее тело — справа от мира: рождена половина клеток в порядке роста, дальше рождения идут по одной на круг.
    val box = sw.contentBox()
    val growEntry = GenomeBodies.entries.filter { it.cells in 200..400 }.minBy { it.slug }
    val grower = sw.growing(GenomeBodies.shape(growEntry.slug), box[2] + 40.0, (box[1] + box[3]) / 2, seed = 0)
    val order = grower.growth!!.order.order
    grower.growth = null // рождения ведёт стенд, а не StandWorld
    var nextBirth = 0
    while (nextBirth < order.size / 2) { val c = grower.particle(order[nextBirth++]); if (st.cellUnborn[c]) world.activate(c) }
    // Новые тела — взрослые, на свободном месте ниже растущего, каждое правее прошлого.
    val freshShapes = GenomeBodies.entries.filter { it.cells in 100..300 }.sortedBy { it.slug }.take(16).map { GenomeBodies.shape(it.slug) }
    var freshX = box[2] + 40.0
    val freshY = box[1] - 40.0
    val freeRadius = st.radius[0]
    var lastFree = -1

    val device = CudaTickDevice()
    world.tickDevice = device
    repeat(3) { world.step() }
    device.resetTimes()

    val names = arrayOf("гибель клетки", "разрыв связи", "рождение клетки", "свободная +", "свободная −",
        "новое тело", "удаление тела", "уплотнение")
    val callNs = Array(names.size) { LongArray(rounds) }
    val afterNs = Array(names.size) { LongArray(rounds) }
    val afterParts = Array(names.size) { LongArray(PARTS) }
    val quietNs = LongArray(rounds)
    val quietParts = LongArray(PARTS)
    val from = 1
    var round = 0
    fun step(acc: LongArray): Long {
        val before = device.partsNs()
        val t = System.nanoTime(); world.step(); val ns = System.nanoTime() - t
        if (round >= from) { val after = device.partsNs(); for (k in 0 until PARTS) acc[k] += after[k] - before[k] }
        return ns
    }
    val live = bodies.toMutableList()
    for (r in 0 until rounds) {
        round = r
        world.step()
        quietNs[r] = step(quietParts)

        val kd = live[(r * 7919) % live.size]
        var cell = kd.first + (r * 31) % kd.count
        for (guard in 0 until kd.count) { if (!st.cellDead[cell]) break; cell = kd.first + (cell - kd.first + 1) % kd.count }
        callNs[0][r] = time { if (!st.cellDead[cell]) world.kill(cell) }; afterNs[0][r] = step(afterParts[0])

        val ec = world.edgeCount
        var e = ((r.toLong() * 104729L) % ec).toInt()
        for (guard in 0 until ec) { if (!world.isEdgeDead(e)) break; e = (e + 1) % ec }
        callNs[1][r] = time { if (!world.isEdgeDead(e)) world.killEdge(e) }; afterNs[1][r] = step(afterParts[1])

        while (nextBirth < order.size && !st.cellUnborn[grower.particle(order[nextBirth])]) nextBirth++
        if (nextBirth < order.size) { val c = grower.particle(order[nextBirth++]); callNs[2][r] = time { world.activate(c) } }
        afterNs[2][r] = step(afterParts[2])

        val fx = (box[0] + (box[2] - box[0]) * ((r * 37) % 100) / 100.0).toFloat() * PHYSICS_PER_GAME_F
        val fy = (box[3] + 10.0).toFloat() * PHYSICS_PER_GAME_F
        var id = -1
        callNs[3][r] = time { id = world.addFree(fx, fy, freeRadius) }; afterNs[3][r] = step(afterParts[3])
        val drop = lastFree; lastFree = id
        callNs[4][r] = time { if (drop >= 0) world.removeFree(drop) }; afterNs[4][r] = step(afterParts[4])

        val shape = freshShapes[r % freshShapes.size]
        callNs[5][r] = time { sw.body(shape, freshX, freshY) }
        freshX += 2 * shape.lx.maxOf { kotlin.math.abs(it) } + 8.0
        afterNs[5][r] = step(afterParts[5])

        val kr = live.removeAt((r * 4099 + 17) % live.size)
        callNs[6][r] = time { world.removeBody(kr.bodyId) }; afterNs[6][r] = step(afterParts[6])
        callNs[7][r] = time { if (world.removedParticles > 0) world.compact() }; afterNs[7][r] = step(afterParts[7])
    }

    fun med(a: LongArray) = a.copyOfRange(from, a.size).sorted().let { it[it.size / 2] } / 1e6
    val measured = (rounds - from).toDouble()
    fun parts(p: LongArray) = PART_NAMES.indices.joinToString(", ") { "${PART_NAMES[it]} %.1f".format(p[it] / 1e6 / measured) }
    val quiet = med(quietNs)
    println("EVENT_CUDA шаг без событий: медиана %.1f мс (по частям, мс: %s)".format(quiet, parts(quietParts)))
    for (k in names.indices) {
        println("EVENT_CUDA %-16s вызов %.2f мс | шаг после %.1f мс, прибавка %.1f мс (по частям: %s)".format(
            names[k], med(callNs[k]), med(afterNs[k]), med(afterNs[k]) - quiet, parts(afterParts[k])))
    }
    println("EVENT_CUDA устройство: ${device.report()}")
    world.tickDevice = null
    device.close()
    exitProcess(0) // общий пул воркеров живёт до конца процесса
}

private const val PARTS = 7
private val PART_NAMES = arrayOf("заливка", "входы", "карта", "приём", "конец тика", "посреди тика", "из карты — подготовка графа")
private val PHYSICS_PER_GAME_F = io.github.some_example_name.physics.lab.stands.PHYSICS_PER_GAME.toFloat()

private inline fun time(block: () -> Unit): Long { val t = System.nanoTime(); block(); return System.nanoTime() - t }
