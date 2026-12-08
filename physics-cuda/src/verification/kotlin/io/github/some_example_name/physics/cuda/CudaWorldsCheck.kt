package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.lab.stands.GenomeBodies
import io.github.some_example_name.physics.lab.stands.StandBody
import io.github.some_example_name.physics.lab.stands.StandWorld
import java.util.concurrent.Executors
import java.util.concurrent.Future

/*
 * Часть 11 (этап 4, docs/CUDA_PORT.md): много независимых миров на карте за один запуск — существа ночного отбора, каждое в
 * своём мире (тело генома игрока, 80–2000 клеток, мышцы гребут со своей фазой). Миры карты шагают все разом
 * (CudaWorlds: свой поток процессора и своё устройство тика у каждого); рядом — такие же миры Kotlin. Каждый тик — хэш
 * физики каждого мира против его двойника Kotlin, в конце — снимок каждого мира целиком. Время тика всех миров: карта
 * (все разом) и Kotlin (все разом, каждый мир в своём потоке, и по очереди в одном потоке).
 */

/** Миров (существ) части 11. */
private const val WORLDS = 8
/** Тиков части 11; первые [WORLD_WARM] — без замера времени (сборка ядер и первая заливка). */
private const val WORLD_TICKS = 60
private const val WORLD_WARM = 5
/** Период гребка мышц существа, тиков. */
private const val STROKE_TICKS = 24

internal fun worldsCheck(): Boolean {
    val entries = GenomeBodies.entries.filter { it.cells in 80..2000 }.shuffled(java.util.Random(20261130L)).take(WORLDS)
    fun build(): List<Pair<StandWorld, StandBody>> = entries.map { e ->
        val w = StandWorld(null).also { it.noSleep() }
        w to w.body(GenomeBodies.shape(e.slug), 0.0, 0.0)
    }
    val gpu = build(); val cpu = build(); val solo = build()
    fun stroke(pair: Pair<StandWorld, StandBody>, k: Int, t: Int) {
        val (w, b) = pair
        if (b.shape.muscleGroups == 0) return
        val phase = 2 * Math.PI * t / STROKE_TICKS + 0.9 * k
        w.muscles(b, (0.85 + 0.15 * StrictMath.sin(phase)).toFloat())
    }
    val runner = CudaWorlds(gpu.map { it.first.world })
    val pool = Executors.newFixedThreadPool(WORLDS) { r -> Thread(r, "kotlin-world").apply { isDaemon = true } }
    var gpuNs = 0L; var gpuOneNs = 0L; var cpuNs = 0L; var soloNs = 0L
    var gpuTicks = 0; var gpuOneTicks = 0
    try {
        for (t in 0 until WORLD_TICKS) {
            // Через тик — разом и по одному: биты от этого не зависят, а замер покажет, помогает ли карте запуск разом.
            val t0 = System.nanoTime()
            if (t % 2 == 0) runner.step { k -> stroke(gpu[k], k, t); gpu[k].first.step() }
            else runner.stepOneByOne { k -> stroke(gpu[k], k, t); gpu[k].first.step() }
            val t1 = System.nanoTime()
            if (t >= WORLD_WARM) { if (t % 2 == 0) { gpuNs += t1 - t0; gpuTicks++ } else { gpuOneNs += t1 - t0; gpuOneTicks++ } }
            val futures = ArrayList<Future<*>>()
            for (k in cpu.indices) futures.add(pool.submit { stroke(cpu[k], k, t); cpu[k].first.step() })
            for (f in futures) f.get()
            val t2 = System.nanoTime()
            for (k in solo.indices) { stroke(solo[k], k, t); solo[k].first.step() }
            val t3 = System.nanoTime()
            if (t >= WORLD_WARM) { cpuNs += t2 - t1; soloNs += t3 - t2 }
            for (k in gpu.indices) {
                val a = gpu[k].first.world.state; val b = cpu[k].first.world.state; val c = solo[k].first.world.state
                val ha = CudaTick.physicsHash(a.px, a.py, a.vx, a.vy, a.n)
                val hb = CudaTick.physicsHash(b.px, b.py, b.vx, b.vy, b.n)
                val hc = CudaTick.physicsHash(c.px, c.py, c.vx, c.vy, c.n)
                if (ha != hb || hb != hc) {
                    println("CUDA_SUBSTEP миры отбора, мир $k (${entries[k].slug}), тик ${t + 1}: хэш физики — карта $ha, Kotlin " +
                        "в своём потоке $hb, Kotlin по очереди $hc; ${runner.report(k)}")
                    return false
                }
            }
        }
        for (k in gpu.indices) {
            val wa = snapshot(gpu[k].first.world); val wb = snapshot(cpu[k].first.world)
            if (!wa.contentEquals(wb)) {
                println("CUDA_SUBSTEP миры отбора, мир $k (${entries[k].slug}): снимок мира расходится; ${runner.report(k)}")
                return false
            }
        }
    } finally {
        runner.close()
        pool.shutdown()
    }
    val particles = gpu.sumOf { it.first.world.state.n }
    val timed = WORLD_TICKS - WORLD_WARM
    println("CUDA_SUBSTEP миры отбора: $WORLDS миров (${entries.joinToString(", ") { "${it.slug} ${it.cells}" }}; частиц " +
        "всего $particles), $WORLD_TICKS тиков, на карте ${runner.deviceTicks} из ${WORLDS * WORLD_TICKS} — побитово каждый " +
        "мир (хэш каждый тик против мира Kotlin в своём потоке и по очереди, снимок мира в конце)")
    for (k in gpu.indices) println("  мир $k: ${runner.report(k)}")
    println(("CUDA_SUBSTEP время тика всех $WORLDS миров (среднее за $timed тиков): карта разом %.2f мс, карта по одному миру " +
        "%.2f мс, Kotlin разом (поток на мир) %.2f мс, Kotlin по очереди в одном потоке %.2f мс")
        .format(gpuNs / 1e6 / maxOf(1, gpuTicks), gpuOneNs / 1e6 / maxOf(1, gpuOneTicks), cpuNs / 1e6 / timed, soloNs / 1e6 / timed))
    return runner.deviceTicks > 0
}

/** Снимок мира (PhysicsWorld.write: уплотняет мир — звать в конце). */
private fun snapshot(world: PhysicsWorld): ByteArray {
    val bytes = java.io.ByteArrayOutputStream()
    java.io.DataOutputStream(bytes).use { world.write(it) }
    return bytes.toByteArray()
}
