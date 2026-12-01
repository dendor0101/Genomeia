package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ПОЛНОТА СПИСКА ПАР ПРИ ЛОКАЛЬНЫХ ОБНОВЛЕНИЯХ (BoundaryContacts.pending, новый закон 29.11.2026). После событий
 * широкая фаза больше не пересобирается целиком: перекладываются только задетые вершины, неподвижные ищут пары
 * обратным поиском. Здесь мир, где идут все такие события — гибель клеток, разрывы, новое тело, смена группы касаний,
 * удаление тела, сон и пробуждение от удара, — а полный перебор пар на каждом подшаге (CT_BPCHECK) ищет касание,
 * которого нет в списке. Проверка проверяет своё: локальные обновления и обратный поиск обязаны случиться, тела —
 * столкнуться, организмы — уснуть и проснуться.
 */
class LocalBroadphaseTest {
    private val link = RustScenes.LINK

    private fun body(x0: Float, y0: Float, cols: Int = 8, rows: Int = 6) =
        RustScenes.lattice(cols, rows, x0 = x0, y0 = y0, muscles = listOf(IntArray(cols) { cols * 2 + it }))

    @Test
    fun eventsKeepCandidateListComplete() {
        val w = PhysicsWorld(PhysicsConfig(mapOf("ISLANDS" to "0", "CT_BPCHECK" to "1")), scale = RustScenes.SCALE)
        w.state.quiet = true
        w.state.contactsOn = true
        w.sleepOn = true
        val a = w.addBody(body(1f, 1f))
        val b = w.addBody(body(1f + 8.2f * link, 1f))
        val c = w.addBody(body(1f, 1f + 6.2f * link))
        // Тело-спящий: стоит в стороне, без мышц и скорости, пока в него не врежется ударник.
        val sleeper = w.addBody(RustScenes.lattice(6, 5, x0 = 1f + 20f * link, y0 = 1f))
        val ct = w.state.contacts!!
        for (k in 0 until w.bodyCount(b)) w.setVelocity(w.bodyFirst(b) + k, -0.6f, 0.05f)
        for (k in 0 until w.bodyCount(c)) w.setVelocity(w.bodyFirst(c) + k, 0.05f, -0.6f)
        var touched = 0
        var slept = 0
        var woke = false
        var striker = -1
        for (t in 0 until 260) {
            val v = if ((t / 12) % 2 == 0) 1f else 0f
            for (m in 0 until w.muscleCount) w.setMuscleTarget(m, v)
            when (t) {
                20 -> for (k in listOf(9, 10, 17, 18)) w.kill(w.bodyFirst(a) + k)
                30 -> for (e in 0 until w.edgeCount step 37) w.killEdge(e)
                45 -> w.addBody(body(1f + 4f * link, 1f + 3f * link, cols = 5, rows = 4))
                60 -> for (k in 0 until 6) w.setContactGroup(w.bodyFirst(c) + k, 3)
                90 -> w.removeBody(b)
                150 -> {
                    // Ударник летит в спящего: касание будит его (пробуждение — тоже событие широкой фазы).
                    striker = w.addBody(RustScenes.lattice(4, 3, x0 = 1f + 14f * link, y0 = 1f + 1f * link))
                    for (k in 0 until w.bodyCount(striker)) w.setVelocity(w.bodyFirst(striker) + k, 1.2f, 0f)
                }
            }
            w.step()
            touched = maxOf(touched, ct.contactCount)
            slept = maxOf(slept, w.state.sleep.asleepCount)
            if (t > 150 && slept > 0 && w.state.sleep.asleepCount < slept) woke = true
        }
        assertEquals("касание не попало в список пар", 0L, ct.bpMissed)
        assertTrue("тела не столкнулись", touched > 0)
        // Событий восемь (гибель, разрывы, новое тело, группа, удаление тела, сон, ударник, пробуждение) — по обновлению
        // на каждое; полная пересборка — одна, первая.
        assertTrue("локальных обновлений широкой фазы мало: ${ct.bpLocal}, полных пересборок ${ct.bpFull}", ct.bpLocal >= 6)
        assertEquals("полная пересборка широкой фазы после событий", 1L, ct.bpFull)
        assertTrue("обратного поиска пар неподвижных не было", ct.bpLocalStatic > 0)
        assertTrue("никто не уснул", slept > 0)
        assertTrue("спящий не проснулся", woke)
        assertTrue("ударника нет", striker >= 0)
    }

    /**
     * Неподвижные частицы появляются прямо в покоящейся ткани (сон выключен — ткань подвижная, но стоит): её вершины
     * от привязок не уезжают и пар заново не ищут, так что касания находит только обратный поиск (queryStatic). Без
     * него — пропуск пары (мутант с выключенным поиском этот тест роняет). Пара «неподвижная с неподвижной» в список
     * не входит по устройству, поэтому ткань здесь не спит.
     */
    @Test
    fun staticAppearingInRestingTissueIsFound() {
        val w = PhysicsWorld(PhysicsConfig(mapOf("ISLANDS" to "0", "CT_BPCHECK" to "1")), scale = RustScenes.SCALE)
        w.state.quiet = true
        w.state.contactsOn = true
        w.sleepOn = false
        val a = w.addBody(RustScenes.lattice(8, 6, x0 = 1f, y0 = 1f))
        val ct = w.state.contacts!!
        repeat(30) { w.step() }
        val statics0 = ct.bpLocalStatic
        var overlaps = 0
        for (k in 0 until 6) {
            val i = w.bodyFirst(a) + k
            val f = w.addFixed(w.state.px[i] + 0.25f * link, w.state.py[i] - 0.2f * link, 0.4f * link)
            // Перекрытие в момент появления: дальше глубокое касание может и убить клетку ткани.
            val j = w.freeParticle(f)
            val dx = w.state.px[i] - w.state.px[j]; val dy = w.state.py[i] - w.state.py[j]
            if (dx * dx + dy * dy < ct.contactDistanceOf(i, j).let { it * it }) overlaps++
        }
        repeat(10) { w.step() }
        assertTrue("неподвижные с тканью не перекрылись", overlaps > 0)
        assertEquals("касание с неподвижной не попало в список пар", 0L, ct.bpMissed)
        assertTrue("обратного поиска не было", ct.bpLocalStatic > statics0)
        assertEquals("полная пересборка широкой фазы после событий", 1L, ct.bpFull)
    }
}
