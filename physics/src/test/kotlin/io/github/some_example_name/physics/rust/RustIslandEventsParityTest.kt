package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * ГИБЕЛЬ ДЕЛАЕТ УСТАРЕВШИМИ КАСАНИЯ ТОЛЬКО СВОИХ ОРГАНИЗМОВ — в Rust так же, как в Kotlin (01.12.2026,
 * BoundaryContacts.markStaleOrganisms, IslandEventsTest).
 *
 * Таран (тело B влетает в A на 80 ед/с: разрывы, пробой, гибель от глубокого касания) и далеко от него пары тел, которые
 * каждый тик снова прижимаются друг к другу: их касания сближаются, и отскок у них идёт в подшагах, где у тарана гибель.
 * Прежде гибель снимала отскок у всего мира, теперь — только у задетых организмов. Сверка Kotlin ↔ Rust каждый тик без
 * островов и с ними (1 и 4 воркера у Rust); и итог Kotlin без островов и с ними — побитово один.
 */
class RustIslandEventsParityTest {
    @Before
    fun needLibrary() {
        assumeTrue("нет библиотеки физики Rust: ${RustPhysics.loadError}", RustPhysics.available)
    }

    private val link = RustScenes.LINK

    private fun ram(): BodyDefinition {
        val a = RustScenes.lattice(10, 8, x0 = 1f, y0 = 1f, muscles = listOf(IntArray(8) { 10 * 3 + it }))
        val b = RustScenes.lattice(8, 6, x0 = 1f + 10 * link + 0.3f * link, y0 = 1.04f)
        return a.concat(b)
    }

    /** Пара соседей номер [k]: два тела вплотную (зазор полсвязи), далеко от тарана и друг от друга. */
    private fun neighbors(k: Int): BodyDefinition {
        val x0 = 1f + (k + 1) * 40 * link
        val a = RustScenes.lattice(6, 5, x0 = x0, y0 = 1f)
        val b = RustScenes.lattice(6, 5, x0 = x0 + 6 * link + 0.5f * link, y0 = 1f + 0.1f * k * link)
        return a.concat(b)
    }

    private fun config(islands: Boolean, workers: Int) = PhysicsConfig(mapOf(
        "ISLANDS" to (if (islands) "1" else "0"), "RB_WORKERS" to workers.toString(), "RB_PARALLEL_MIN" to "0"))

    private fun push(p: RustScenes.Pair, from: Int, to: Int, vx: Float) {
        for (c in from until to) { p.k.setVelocity(c, vx, 0f); p.r.setVelocity(c, vx, 0f); p.k.wake(c); p.r.wake(c) }
    }

    private fun run(islands: Boolean, workers: Int): FloatArray {
        RustScenes.Pair(config(islands, workers), contacts = true).use { p ->
            p.k.addBody(ram()); p.r.addBody(ram())
            for (k in 0 until PAIRS) { p.k.addBody(neighbors(k)); p.r.addBody(neighbors(k)) }
            p.check("загрузка")
            push(p, 80, 128, -80f)
            var islandTicks = 0
            for (t in 0 until TICKS) {
                for (k in 0 until PAIRS) {
                    val first = 128 + 60 * k
                    push(p, first, first + 30, 0.3f); push(p, first + 30, first + 60, -0.3f)
                }
                p.step("таран и прижатые соседи, острова $islands, воркеров $workers")
                if (p.k.state.islandsLastTick > 0) islandTicks++
            }
            val st = p.k.state
            println("острова $islands, воркеров $workers: погибших ${st.deadCount}, разрывов ${st.tornTotal}, " +
                "тиков с островами $islandTicks, откатов ${st.islandAborts}")
            assertTrue("таран никого не убил — гибель не проверена", st.deadCount > 0)
            if (islands) assertTrue("островов не было", islandTicks > TICKS / 2)
            val n = st.n
            return st.px.copyOf(n) + st.py.copyOf(n) + st.vx.copyOf(n) + st.vy.copyOf(n)
        }
    }

    @Test
    fun killsDoNotTouchFarContactsInBothEngines() {
        val off = run(islands = false, workers = 4)
        for (w in intArrayOf(1, 4)) {
            val on = run(islands = true, workers = w)
            assertArrayEquals("Kotlin: острова и весь мир разошлись (воркеров $w)", off, on, 0.0f)
        }
    }

    private companion object {
        const val PAIRS = 4
        const val TICKS = 60
    }
}
