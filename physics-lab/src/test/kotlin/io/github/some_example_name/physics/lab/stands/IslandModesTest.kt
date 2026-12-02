package io.github.some_example_name.physics.lab.stands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ОСТРОВА И «ВЕСЬ МИР» — ОДНИ БИТЫ НА СЦЕНАХ РОСТА (детерминизм островов, 01.12.2026). Режим островов игра выбирает по
 * замеру времени и в журнал не пишет, поэтому любое различие бит ломает повтор .bug на другой машине. Здесь две сцены
 * каталога, на которых режимы расходились:
 *  - vo-0/stroke-p4 — список пар обновлялся через подшаг, и касание в растущем теле пропадало по истории привязок
 *    (тик 302, пара 619–642);
 *  - a-10-pauk-2/stroke-p4 — откат CCD уводил вершину от привязки дальше полузапаса, и касание рядом с ней находилось или
 *    нет по истории привязок соседа (тик 1295, пара 954–966).
 * Проверка проверяет своё: острова в сценах складываются и откатываются, CCD режет подшаги. Второй тест ловит ту же дыру
 * без островов — полным перебором пар (CT_BPCHECK) и после отката CCD; мутант без перепривязки (refreshAfterCcd) роняет оба.
 */
class IslandModesTest {
    private fun world(s: Scenario, islands: String, extra: Map<String, String> = emptyMap()): StandWorld {
        val w = StandWorld(execution = mapOf("ISLANDS" to islands) + extra)
        Variation.use(s.variation) { s.setup(w); w.defaultPremise() }
        return w
    }

    @Test fun growthScenesSameBitsWithAndWithoutIslands() {
        for (id in listOf(VO, SPIDER)) {
            val s = Catalog.all().first { it.id == id }
            val a = world(s, "0"); val b = world(s, "1")
            var islandTicks = 0
            for (t in 0 until s.ticks) {
                Variation.use(s.variation) { a.step(); b.step() }
                if (b.world.state.islandsLastTick > 0) islandTicks++
                val sa = a.world.state; val sb = b.world.state
                assertEquals("$id: число частиц, тик ${a.tick}", sa.n, sb.n)
                for (i in 0 until sa.n) {
                    if (sa.px[i].toRawBits() != sb.px[i].toRawBits() || sa.py[i].toRawBits() != sb.py[i].toRawBits() ||
                        sa.vx[i].toRawBits() != sb.vx[i].toRawBits() || sa.vy[i].toRawBits() != sb.vy[i].toRawBits()) {
                        fail("$id: острова разошлись с «весь мир» на тике ${a.tick}, частица $i")
                    }
                }
            }
            assertTrue("$id: островов не было", islandTicks > 0)
            assertTrue("$id: откатов островов не было", b.world.state.islandAborts > 0)
        }
    }

    @Test fun pairListCompleteAfterCcdOnSpider() {
        val s = Catalog.all().first { it.id == SPIDER }
        val w = world(s, "0", mapOf("CT_BPCHECK" to "1"))
        for (t in 0 until s.ticks) Variation.use(s.variation) { w.step() }
        val ct = w.world.state.contacts!!
        assertTrue("CCD ни разу не резал подшаг", ct.dbgCcdTotal > 0)
        assertEquals("касание не попало в список пар", 0L, ct.bpMissed)
    }

    private companion object {
        const val VO = "gen-grow/vo-0/stroke-p4"
        const val SPIDER = "gen-grow/a-10-pauk-2/stroke-p4"
    }
}
