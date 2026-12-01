package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ПЕРЕПОЛНЕНИЕ НОМЕРА ПРОХОДА ПОИСКА ПАР (BoundaryContacts.renewQueryMarks; нашла сессия rust-port 01.12.2026). Номер
 * растёт на каждую вершину запроса и на большом мире проходит круг Int за часы игры. Тогда он совпадает со старой
 * пометкой соседа, и пара пропадает, а в параллельном поиске — ещё и по-разному от прогона к прогону. Здесь номер
 * ставится за порог, а пометки — на номера, которые пойдут следом, как будто они остались от прошлого круга. Каждый тик
 * после этого номер обязан быть мал, а пометки — не больше номера; ни одной пары не должно потеряться (CT_BPCHECK), биты —
 * как у того же мира без отравления. Режимы: один поток, воркеры (ParallelCandidates), острова (копии делят с миром
 * пометки). Мутанты: без обновления падает проверка номера, а обнуление номера без пометок — проверка пометок.
 */
class QueryStampRenewTest {
    private val link = RustScenes.LINK

    private fun body(x0: Float, y0: Float) = RustScenes.lattice(12, 10, x0 = x0, y0 = y0,
        muscles = listOf(IntArray(12) { 24 + it }, IntArray(12) { 84 + it }))

    private fun world(workers: Int, islands: Boolean): PhysicsWorld {
        // CT_BPCHECK — только без островов: перебор идёт по вершинам мира против списка пар мира, а пары островов живут
        // в их копиях, так что при островах он насчитал бы пропуски и у мира без отравления (как и LocalBroadphaseTest).
        // RB_PARALLEL_MIN=0: воркеры и на маленьком мире (иначе он целиком идёт в одном потоке).
        val keys = mutableMapOf("ISLANDS" to (if (islands) "1" else "0"), "RB_WORKERS" to workers.toString(), "RB_PARALLEL_MIN" to "0")
        if (!islands) keys["CT_BPCHECK"] = "1"
        val cfg = PhysicsConfig(keys)
        val w = PhysicsWorld(cfg, workers = if (workers > 1) PhysicsWorkers.shared(workers) else null, scale = RustScenes.SCALE)
        w.state.quiet = true
        w.state.contactsOn = true
        if (islands) {
            // Тела порознь: каждое — свой остров.
            for (k in 0 until 6) w.addBody(body(1f + (k % 3) * 30f * link, 1f + (k / 3) * 30f * link))
        } else {
            // Тела летят друг в друга: много перекладываемых вершин и касаний.
            val a = w.addBody(body(1f, 1f))
            val b = w.addBody(body(1f + 12.4f * link, 1f))
            val c = w.addBody(body(1f, 1f + 10.4f * link))
            val d = w.addBody(body(1f + 12.4f * link, 1f + 10.4f * link))
            fun push(id: Int, vx: Float, vy: Float) { for (k in 0 until w.bodyCount(id)) w.setVelocity(w.bodyFirst(id) + k, vx, vy) }
            push(a, 0.5f, 0.5f); push(b, -0.6f, 0.05f); push(c, 0.05f, -0.6f); push(d, -0.5f, -0.5f)
        }
        return w
    }

    private fun drive(w: PhysicsWorld, t: Int, islands: Boolean) {
        val v = if ((t / 10) % 2 == 0) 1f else 0f
        for (m in 0 until w.muscleCount) w.setMuscleTarget(m, if (m % 2 == 0) v else 1f - v)
        // Толчок сразу после отравления: перекладываемых вершин за раз больше PARALLEL_QUERY_MIN, иначе поиск пар идёт
        // в одном потоке и пометки воркеров не проверяются.
        if (t == 40 && !islands) for (b in 0 until w.bodyIds) {
            val s = if (b % 2 == 0) 1f else -1f
            for (k in 0 until w.bodyCount(b)) w.setVelocity(w.bodyFirst(b) + k, 2.5f * s, 0.8f * s)
        }
        w.step()
    }

    private fun check(workers: Int, islands: Boolean) {
        val label = "воркеров $workers${if (islands) ", острова" else ""}"
        val ref = world(workers, islands)
        val w = world(workers, islands)
        val ct = w.state.contacts!!
        for (t in 0 until 40) { drive(ref, t, islands); drive(w, t, islands) }
        // Как будто Int прошёл почти круг: номер за порогом, пометки — номера, которые пойдут следом.
        ct.dbgSetQueryStamp(markValue = BoundaryContacts.STAMP_RENEW_AT + 5, stampValue = BoundaryContacts.STAMP_RENEW_AT + 1)
        var islandTicks = 0
        for (t in 40 until 80) {
            drive(ref, t, islands); drive(w, t, islands)
            if (w.state.islandsLastTick > 0) islandTicks++
            for ((k, s) in ct.dbgQueryStamps().withIndex()) {
                val who = if (k == 0) "мира" else "воркера ${k - 1}"
                assertTrue("$label, тик $t: номер прохода $who не обновлён: ${s[0]}", s[0] in 0 until 100_000_000)
                assertTrue("$label, тик $t: пометка $who ${s[1]} больше номера ${s[0]} — следующий круг её найдёт", s[1] <= s[0])
            }
        }
        val stamps = ct.dbgQueryStamps()
        assertTrue("$label: поиска пар после обновления не было", stamps.any { it[0] > 0 })
        if (workers > 1 && !islands) assertTrue("$label: параллельного поиска пар после обновления не было " +
            "(номера воркеров: ${stamps.drop(1).joinToString { it[0].toString() }})", stamps.size > 1 && stamps.drop(1).any { it[0] > 0 })
        if (islands) assertTrue("$label: островов мало: $islandTicks тиков из 40", islandTicks > 30)
        assertEquals("$label: касание не попало в список пар", 0L, ct.bpMissed)
        val s0 = ref.state; val s1 = w.state
        assertTrue("$label: биты разошлись с миром без отравления",
            java.util.Arrays.equals(s0.px, s1.px) && java.util.Arrays.equals(s0.py, s1.py) &&
                java.util.Arrays.equals(s0.vx, s1.vx) && java.util.Arrays.equals(s0.vy, s1.vy))
    }

    @Test fun singleThread() = check(1, islands = false)

    @Test fun parallelCandidates() = check(3, islands = false)

    @Test fun islands() = check(3, islands = true)
}
