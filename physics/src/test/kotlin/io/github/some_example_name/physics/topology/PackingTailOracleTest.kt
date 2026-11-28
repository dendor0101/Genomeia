package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * УПАКОВКА ПО МЕСТУ = ПОЛНАЯ (задача «без пересборок мира», 28.11.2026), с тем, что новое тело наследует из хвоста
 * списков. Два одинаковых мира: в одном каждая упаковка полная (forceFullPacking — как до 28.11), в другом по месту.
 *
 * Полная упаковка оставляла за новой длиной значения записей на тик разрыва, и новое тело брало их себе: выдержку
 * пластики (conHold, triHold) и возраст дорастания. Чтобы эти значения что-то значили, между разрывом и новым телом
 * выдержка живых связей и треугольников переписывается — одинаково в обоих мирах, по ребру и номеру треугольника: у
 * упаковки по месту записи на местах будущего хвоста ещё живые и получают новые значения, у полной хвост уже отстал.
 * Сверяются выдержки всех живых записей по ребру и номеру треугольника сразу после нового тела и положения частиц
 * после шагов. Ошибка в хвосте (restoreTailCons, restoreTailTris) этот тест роняет.
 */
class PackingTailOracleTest {
    private fun body(x0: Float, y0: Float, cols: Int, rows: Int): BodyDefinition = RustScenes.lattice(cols, rows, x0, y0)

    private fun world(full: Boolean): PhysicsWorld =
        PhysicsWorld(PhysicsConfig(), scale = RustScenes.SCALE).also { it.state.quiet = true; it.state.forceFullPacking = full }

    /** Выдержка живых связей по ребру и треугольников по номеру — то, что одинаково у обеих раскладок. */
    private fun holds(st: BodyState): Pair<Map<Int, Int>, Map<Int, Int>> {
        val cons = HashMap<Int, Int>()
        for (c in 0 until st.conCount) {
            val e = st.conEdge[c]
            if (st.baked.edgeDead[e]) continue
            cons[e] = if (c < st.conHold.size) st.conHold[c].toInt() else -1
        }
        val tris = HashMap<Int, Int>()
        for (t in 0 until st.triCount) {
            val id = st.triId[t]
            if (!st.baked.triAlive[id]) continue
            tris[id] = if (t < st.triHold.size) st.triHold[t].toInt() else -1
        }
        return cons to tris
    }

    /** Переписать выдержку живых записей значением от ребра и номера треугольника (одинаково в обоих мирах). */
    private fun stamp(st: BodyState, salt: Int) {
        for (c in 0 until st.conCount) {
            val e = st.conEdge[c]
            if (c < st.conHold.size && !st.baked.edgeDead[e]) st.conHold[c] = ((e * 7 + salt) % 60 + 1).toByte()
        }
        for (t in 0 until st.triCount) {
            val id = st.triId[t]
            if (t < st.triHold.size && st.baked.triAlive[id]) st.triHold[t] = ((id * 5 + salt) % 60 + 1).toByte()
        }
    }

    @Test fun tailInheritedByNewBodyMatchesFullPacking() {
        val worlds = listOf(world(full = true), world(full = false))
        // Растущее тело (половина клеток не рождена): пока оно есть, упаковка идёт на каждом тике с разрывом, как в игре
        // (compactionDue считает нерождённые треугольники мёртвыми). Разрывы и гибель — в целом теле A.
        val grow = body(0f, 0f, 12, 10)
        val born = BooleanArray(grow.count) { it < grow.count / 2 }
        var a = -1
        for (w in worlds) {
            w.addBody(grow, born)
            a = w.addBody(body(1.6f, 0f, 14, 10))
            w.addBody(body(3.0f, 0f, 9, 7))
        }
        repeat(3) { for (w in worlds) w.step() }
        assertTrue("выдержка пластики не заведена — тесту нечего сверять", worlds[1].state.conHold.isNotEmpty())
        var deferredSeen = 0
        for (round in 0 until 8) {
            // Разрывы и гибель в теле A: у упаковки по месту записи остаются в списке, у полной хвост сдвигается.
            for (w in worlds) {
                val st = w.state
                val first = w.bodyFirst(a); val count = w.bodyCount(a)
                val cell = first + (round * 29) % count
                if (!st.cellDead[cell]) w.kill(cell)
                val ec = st.baked.edgeCount
                var e = (round * 104729) % ec
                for (guard in 0 until ec) {
                    val u = st.baked.edgeU(e)
                    if (!st.baked.edgeDead[e] && u >= first && u < first + count) break
                    e = (e + 1) % ec
                }
                if (!st.baked.edgeDead[e]) st.killEdgeNow(e)
                w.step()
                stamp(st, round)
                w.step()
                stamp(st, round + 11)
            }
            if (worlds[1].state.deferredDeadCons > 0) deferredSeen++
            assertEquals("круг $round: до нового тела", holds(worlds[0].state), holds(worlds[1].state))
            for (w in worlds) w.addBody(body(4.4f + round * 1.2f, 0f, 7 + round % 3, 6))
            assertEquals("круг $round: выдержка после нового тела", holds(worlds[0].state), holds(worlds[1].state))
            repeat(2) { for (w in worlds) w.step() }
            val a = worlds[0].state; val b = worlds[1].state
            assertEquals("круг $round: частиц", a.n, b.n)
            for (i in 0 until a.n) {
                assertEquals("круг $round: x частицы $i", a.px[i].toRawBits(), b.px[i].toRawBits())
                assertEquals("круг $round: y частицы $i", a.py[i].toRawBits(), b.py[i].toRawBits())
            }
        }
        assertTrue("упаковка по месту ни разу не отложила записи ($deferredSeen)", deferredSeen >= 4)
    }

    /** Цель дорастания живых связей по ребру (−1 — за длиной массива: связь «не дорастает»). */
    private fun growth(st: BodyState): Map<Int, Int> {
        val r = HashMap<Int, Int>()
        for (c in 0 until st.conCount) {
            val e = st.conEdge[c]
            if (st.baked.edgeDead[e]) continue
            r[e] = if (c < st.conGrowTarget.size) st.conGrowTarget[c].toRawBits() else -1
        }
        return r
    }

    /**
     * ОКНО КОРОТКИХ МАССИВОВ: после нового тела conGrowTarget короче списка, пока не родится клетка. Полная упаковка в
     * этом окне переносит записи нового тела из-за длины массива ниже неё без копии, и они берут цель дорастания прежних
     * хозяев мест (связь «дорастает» — её не держит предел длины). Упаковка по месту обязана в этом окне быть полной
     * (auxListsShort). Связи тела G перед новым телом «дорастают» — цель по ребру, одинаково в обоих мирах.
     */
    @Test fun shortGrowthArraysAfterNewBodyMatchFullPacking() {
        val worlds = listOf(world(full = true), world(full = false))
        var a = -1; var g = -1
        for (w in worlds) {
            a = w.addBody(body(0f, 0f, 14, 10))
            w.addBody(body(1.6f, 0f, 9, 7))
            g = w.addBody(body(3.0f, 0f, 12, 10))
        }
        repeat(3) { for (w in worlds) w.step() }
        var shortSeen = 0
        for (round in 0 until 6) {
            for (w in worlds) {
                val st = w.state
                // Как startLinkGrowth: длина — по числу связей описания.
                if (st.conGrowTarget.size < st.body.linkCount) st.conGrowTarget = st.conGrowTarget.copyOf(st.body.linkCount)
                val first = w.bodyFirst(g); val count = w.bodyCount(g)
                for (c in 0 until st.conCount) {
                    val i = st.conA[c]
                    if (i >= first && i < first + count && !st.baked.edgeDead[st.conEdge[c]])
                        st.conGrowTarget[c] = st.conRest[c] * 1.01f + (st.conEdge[c] % 7) * 1e-4f
                }
                w.addBody(body(4.6f + round * 1.2f, 0f, 7, 6))
            }
            if (worlds[1].state.auxListsShort()) shortSeen++
            // Разрывов хватает на порог упаковки (compactionDue: 1/64 списка) — она идёт на этом же тике.
            for (w in worlds) {
                val st = w.state
                val first = w.bodyFirst(a); val count = w.bodyCount(a)
                val ec = st.baked.edgeCount
                var e = (round * 104729) % ec
                var killed = 0
                for (guard in 0 until ec) {
                    val u = st.baked.edgeU(e)
                    if (!st.baked.edgeDead[e] && u >= first && u < first + count) { st.killEdgeNow(e); if (++killed == 24) break }
                    e = (e + 7) % ec
                }
                w.step()
            }
            assertEquals("круг $round: цели дорастания", growth(worlds[0].state), growth(worlds[1].state))
            repeat(2) { for (w in worlds) w.step() }
            val x = worlds[0].state; val y = worlds[1].state
            for (i in 0 until x.n) {
                assertEquals("круг $round: x частицы $i", x.px[i].toRawBits(), y.px[i].toRawBits())
                assertEquals("круг $round: y частицы $i", x.py[i].toRawBits(), y.py[i].toRawBits())
            }
        }
        assertTrue("окно коротких массивов ни разу не открылось ($shortSeen)", shortSeen >= 4)
    }
}
