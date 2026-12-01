package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * ПЕРЕПОЛНЕНИЕ НОМЕРА ПРОХОДА ПОИСКА ПАР В RUST (BoundaryContacts::renew_query_marks; Kotlin 3bcfb151, оракул Kotlin —
 * QueryStampRenewTest). Номер растёт на каждую вершину запроса и на большом мире проходит круг i32 за часы игры; тогда
 * он совпадает со старой пометкой соседа, и пара пропадает. Здесь в обоих мирах пары (Kotlin и Rust) номер ставится за
 * порог, а пометки — на номера, которые пойдут следом, как будто они остались от прошлого круга. Каждый тик после этого
 * у Rust номер обязан быть мал, а пометки — не больше номера, и отпечаток обязан совпасть с Kotlin (тот обновляет у себя
 * так же): Rust без обновления терял бы пары и расходился. Режимы: один поток, воркеры (ParallelCandidates), острова
 * (копии делят с миром пометки).
 */
class RustQueryStampRenewTest {
    @Before
    fun needLibrary() {
        assumeTrue("нет библиотеки физики Rust: ${RustPhysics.loadError}", RustPhysics.available)
    }

    private val link = RustScenes.LINK

    private fun body(x0: Float, y0: Float) = RustScenes.lattice(12, 10, x0 = x0, y0 = y0,
        muscles = listOf(IntArray(12) { 24 + it }, IntArray(12) { 84 + it }))

    private fun config(workers: Int, islands: Boolean) = PhysicsConfig(mapOf(
        "ISLANDS" to (if (islands) "1" else "0"), "RB_WORKERS" to workers.toString(), "RB_PARALLEL_MIN" to "0"))

    private fun setVelocity(p: RustScenes.Pair, id: Int, vx: Float, vy: Float) {
        for (k in 0 until p.k.bodyCount(id)) {
            val i = p.k.bodyFirst(id) + k
            p.k.setVelocity(i, vx, vy); p.r.setVelocity(i, vx, vy)
        }
    }

    private fun scene(p: RustScenes.Pair, islands: Boolean) {
        if (islands) {
            // Тела порознь: каждое — свой остров.
            for (k in 0 until 6) {
                val b = body(1f + (k % 3) * 30f * link, 1f + (k / 3) * 30f * link)
                p.k.addBody(b); p.r.addBody(b)
            }
        } else {
            // Тела летят друг в друга: много перекладываемых вершин и касаний.
            val ids = listOf(body(1f, 1f), body(1f + 12.4f * link, 1f), body(1f, 1f + 10.4f * link),
                body(1f + 12.4f * link, 1f + 10.4f * link)).map { b -> p.k.addBody(b).also { p.r.addBody(b) } }
            setVelocity(p, ids[0], 0.5f, 0.5f); setVelocity(p, ids[1], -0.6f, 0.05f)
            setVelocity(p, ids[2], 0.05f, -0.6f); setVelocity(p, ids[3], -0.5f, -0.5f)
        }
        p.check("начало")
    }

    private fun drive(p: RustScenes.Pair, t: Int, islands: Boolean, label: String) {
        val v = if ((t / 10) % 2 == 0) 1f else 0f
        for (m in 0 until p.k.muscleCount) {
            val target = if (m % 2 == 0) v else 1f - v
            p.k.setMuscleTarget(m, target); p.r.setMuscleTarget(m, target)
        }
        // Толчок сразу после отравления: перекладываемых вершин за раз больше PARALLEL_QUERY_MIN, иначе поиск пар идёт
        // в одном потоке и пометки воркеров не проверяются.
        if (t == 40 && !islands) for (b in 0 until p.k.bodyIds) {
            val s = if (b % 2 == 0) 1f else -1f
            setVelocity(p, b, 2.5f * s, 0.8f * s)
        }
        p.step("$label, тик $t")
    }

    private fun check(workers: Int, islands: Boolean) {
        val label = "воркеров $workers${if (islands) ", острова" else ""}"
        RustScenes.Pair(config(workers, islands), contacts = true).use { p ->
            scene(p, islands)
            for (t in 0 until 40) drive(p, t, islands, label)
            // Как будто i32 прошёл почти круг: номер за порогом, пометки — номера, которые пойдут следом (в обоих мирах).
            val stamp = BoundaryContacts.STAMP_RENEW_AT + 1
            p.k.state.contacts!!.dbgSetQueryStamp(markValue = stamp + 4, stampValue = stamp)
            p.r.dbgSetQueryStamp(stamp + 4, stamp)
            for (t in 40 until 80) {
                drive(p, t, islands, label)
                for ((k, s) in p.r.dbgQueryStamps().withIndex()) {
                    val who = if (k == 0) "мира" else "воркера ${k - 1}"
                    assertTrue("$label, тик $t: номер прохода $who у Rust не обновлён: ${s[0]}", s[0] in 0 until 100_000_000)
                    assertTrue("$label, тик $t: пометка $who у Rust ${s[1]} больше номера ${s[0]}", s[1] <= s[0])
                }
            }
            val stamps = p.r.dbgQueryStamps()
            assertTrue("$label: поиска пар после обновления у Rust не было", stamps.any { it[0] > 0 })
            if (workers > 1 && !islands) assertTrue("$label: параллельного поиска пар у Rust после обновления не было " +
                "(номера воркеров: ${stamps.drop(1).joinToString { it[0].toString() }})",
                stamps.size > 1 && stamps.drop(1).any { it[0] > 0 })
        }
    }

    @Test fun singleThread() = check(1, islands = false)

    @Test fun parallelCandidates() = check(3, islands = false)

    @Test fun islands() = check(3, islands = true)
}
