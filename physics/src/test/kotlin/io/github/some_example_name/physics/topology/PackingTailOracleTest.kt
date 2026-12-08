package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * УПАКОВКА ПО МЕСТУ = ПОЛНАЯ (задача «без пересборок мира», 28.11.2026), и новое тело — со значениями по умолчанию.
 * Два одинаковых мира: в одном каждая упаковка полная (forceFullPacking — как до 28.11), в другом по месту — её мёртвые
 * записи доживают до полной упаковки по доле и переживают новые тела (закон нового тела 01.12.2026: перенумерации перед
 * телом нет, DeferredPacking.kt).
 *
 * За новой длиной списков полная упаковка оставляет значения прежних хозяев мест, упаковка по месту — свои; до закона
 * 01.12.2026 новое тело их наследовало (выдержку пластики conHold/triHold, возраст и цель дорастания, волокно). Чтобы
 * остатки были ненулевыми и разными, между разрывом и новым телом выдержка живых записей переписывается — одинаково в
 * обоих мирах, по ребру и номеру треугольника. Сверяются: значения по умолчанию у всех записей нового тела в обоих мирах,
 * выдержки живых записей по ребру и номеру треугольника, положения частиц после шагов. Новое тело, взявшее остатки мест
 * (мутант «без умолчаний в appendBody»), этот тест роняет.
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

    /**
     * Места за концом списков — заметным «мусором», одинаково в обоих мирах: так выглядят остатки прежних хозяев мест (сдвиг
     * упаковки их не чистит). Сами по себе остатки там чаще нули — за шаг пластичность сбрасывает выдержку, — и тело, взявшее
     * их вместо умолчаний, проверка бы не заметила.
     */
    private fun poisonTail(st: BodyState) {
        if (st.conHold.size > st.conCount) java.util.Arrays.fill(st.conHold, st.conCount, st.conHold.size, 77.toByte())
        if (st.conGrowAge.size > st.conCount) java.util.Arrays.fill(st.conGrowAge, st.conCount, st.conGrowAge.size, 77.toByte())
        if (st.conGrowTarget.size > st.conCount) java.util.Arrays.fill(st.conGrowTarget, st.conCount, st.conGrowTarget.size, 9.9f)
        if (st.conFiberC2.size > st.conCount) java.util.Arrays.fill(st.conFiberC2, st.conCount, st.conFiberC2.size, 0.37f)
        if (st.triHold.size > st.triCount) java.util.Arrays.fill(st.triHold, st.triCount, st.triHold.size, 77.toByte())
    }

    /** Записи нового тела — места [con0, conCount) и [tri0, triCount) — со значениями по умолчанию (закон 01.12.2026). */
    private fun assertDefaults(label: String, st: BodyState, con0: Int, tri0: Int) {
        for (c in con0 until st.conCount) {
            if (c < st.conHold.size) assertEquals("$label: выдержка связи $c", 0, st.conHold[c].toInt())
            if (c < st.conGrowAge.size) assertEquals("$label: возраст дорастания связи $c", 0, st.conGrowAge[c].toInt())
            if (c < st.conGrowTarget.size) assertEquals("$label: цель дорастания связи $c", 0f, st.conGrowTarget[c], 0f)
            if (c < st.conFiberC2.size) assertEquals("$label: волокно связи $c", 1f, st.conFiberC2[c], 0f)
        }
        for (t in tri0 until st.triCount)
            if (t < st.triHold.size) assertEquals("$label: выдержка треугольника $t", 0, st.triHold[t].toInt())
    }

    @Test fun newBodyStartsWithDefaultsUnderBothPackings() {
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
                if (!st.baked.edgeDead[e]) w.killEdge(e)
                w.step()
                stamp(st, round)
                w.step()
                stamp(st, round + 11)
            }
            if (worlds[1].state.deferredDeadCons > 0) deferredSeen++
            assertEquals("круг $round: до нового тела", holds(worlds[0].state), holds(worlds[1].state))
            for ((k, w) in worlds.withIndex()) {
                val st = w.state
                val con0 = st.conCount; val tri0 = st.triCount
                poisonTail(st)
                w.addBody(body(4.4f + round * 1.2f, 0f, 7 + round % 3, 6))
                assertDefaults("круг $round, ${if (k == 0) "полная" else "по месту"}", st, con0, tri0)
            }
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

    /** Цель дорастания живых связей по ребру; за длиной массива — значение по умолчанию (0: связь «не дорастает»). */
    private fun growth(st: BodyState): Map<Int, Int> {
        val r = HashMap<Int, Int>()
        for (c in 0 until st.conCount) {
            val e = st.conEdge[c]
            if (st.baked.edgeDead[e]) continue
            r[e] = if (c < st.conGrowTarget.size) st.conGrowTarget[c].toRawBits() else 0
        }
        return r
    }

    /**
     * ОКНО КОРОТКИХ МАССИВОВ: после нового тела conGrowTarget короче списка, пока не родится клетка. До нового закона
     * (29.11.2026) полная упаковка в этом окне переносила записи нового тела из-за длины массива ниже неё без копии, и
     * они брали цель дорастания прежних хозяев мест, — повторить это могла только полная, и упаковка в окне шла полной
     * (проход по миру на первом разрыве после каждого нового тела). Теперь запись из-за длины при сдвиге получает
     * значение по умолчанию, и упаковка по месту, которая записей не двигает, даёт то же самое — без полной. Связи
     * тела G перед новым телом «дорастают» — цель по ребру, одинаково в обоих мирах.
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
                    if (!st.baked.edgeDead[e] && u >= first && u < first + count) { w.killEdge(e); if (++killed == 24) break }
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

    /**
     * СДВИГ В ОКНЕ КОРОТКИХ МАССИВОВ (закон 29.11.2026; сцена — как shortArraysShiftedByRenumberingMatch у Rust, нашёл
     * пробел его мутант). Массив цели дорастания кончается ровно перед связями тела N. Разрывы в теле A: у полной упаковки
     * записи N сразу сдвигаются внутрь массива, у упаковки по месту мёртвые записи A остаются и переживают следующее тело M
     * (закон нового тела 01.12.2026: перенумерации перед телом нет), а сдвигает их полная упаковка по доле. Запись из-за
     * длины массива обязана получить значение по умолчанию у обеих — иначе связь N берёт цель дорастания связи G,
     * стоявшей там прежде (мутант «сдвиг без значения по умолчанию» в packWorkingLists этот тест роняет).
     */
    @Test fun shortArraysShiftedByRenumberingMatch() {
        val worlds = listOf(world(full = true), world(full = false))
        var a = -1; var g = -1
        for (w in worlds) {
            a = w.addBody(body(0f, 0f, 14, 10))
            g = w.addBody(body(1.6f, 0f, 9, 7))
        }
        repeat(3) { for (w in worlds) w.step() }
        var shifted = 0
        for (round in 0 until 6) {
            for (w in worlds) {
                val st = w.state
                // Цель дорастания у связей G; массив — ровно до конца нынешнего списка.
                if (st.conGrowTarget.size < st.conCount) st.conGrowTarget = st.conGrowTarget.copyOf(st.conCount)
                val gFirst = w.bodyFirst(g); val gCount = w.bodyCount(g)
                for (c in 0 until st.conCount) {
                    val i = st.conA[c]
                    if (i >= gFirst && i < gFirst + gCount && !st.baked.edgeDead[st.conEdge[c]])
                        st.conGrowTarget[c] = st.conRest[c] * 1.01f + (st.conEdge[c] % 5) * 1e-4f
                }
                // Тело N — его связи за длиной массива.
                w.addBody(body(3.0f + round * 1.2f, 0f, 6, 5))
                // Разрывы в A перед следующим телом.
                val first = w.bodyFirst(a); val count = w.bodyCount(a)
                val ec = st.baked.edgeCount
                var e = (round * 104729) % ec
                var killed = 0
                for (guard in 0 until ec) {
                    val u = st.baked.edgeU(e)
                    if (!st.baked.edgeDead[e] && u >= first && u < first + count) { w.killEdge(e); if (++killed == 24) break }
                    e = (e + 7) % ec
                }
                w.step()
                if (w === worlds[1] && st.deferredDeadCons > 0 && st.conGrowTarget.size < st.conCount) shifted++
                // Тело M: у упаковки по месту дописывается за мёртвыми записями A, записи N остаются за длиной массива.
                w.addBody(body(3.0f + round * 1.2f, 1.0f, 5, 4))
            }
            assertEquals("круг $round: цели дорастания", growth(worlds[0].state), growth(worlds[1].state))
            repeat(2) { for (w in worlds) w.step() }
            val x = worlds[0].state; val y = worlds[1].state
            for (i in 0 until x.n) {
                assertEquals("круг $round: x частицы $i", x.px[i].toRawBits(), y.px[i].toRawBits())
                assertEquals("круг $round: y частицы $i", x.py[i].toRawBits(), y.py[i].toRawBits())
            }
        }
        assertTrue("мёртвые записи в окне коротких массивов ни разу не дожили до нового тела ($shifted)", shifted >= 3)
    }

    /**
     * ДОПИСАННОЕ РАСТУЩЕЕ ТЕЛО (зигота, почти все клетки не рождены) и упаковка по месту. markUnborn гасит рёбра
     * нерождённых клеток нового тела, и их треугольники умирают как нерождённые — из рабочего списка они не выбывают
     * (родятся клетки — оживут). До 29.11.2026 они попадали в выбывшие: упаковка по месту отмечала их выброшенными, а
     * перенумерация перед следующим телом (её нет с 01.12.2026) выбросила бы их из списка; повтор записи игры падал в
     * хвосте упаковки, как только упаковка после нового тела перестала быть полной. Здесь — разрывы в соседнем теле,
     * рождения в растущем и новые тела, сверка с миром, где каждая упаковка полная.
     */
    @Test fun appendedGrowingBodyKeepsUnbornTriangles() {
        val worlds = listOf(world(full = true), world(full = false))
        var a = -1; var g = -1
        val zygote = body(2.0f, 0f, 10, 8)
        val born = BooleanArray(zygote.count).also { it[zygote.count / 2] = true }
        for (w in worlds) {
            a = w.addBody(body(0f, 0f, 14, 10))
            repeat(2) { w.step() }
            g = w.addBody(zygote, born)
        }
        var births = 0
        for (round in 0 until 8) {
            for (w in worlds) {
                val st = w.state
                // Разрывы в теле A — упаковка идёт на этом же тике.
                val first = w.bodyFirst(a); val count = w.bodyCount(a)
                val ec = st.baked.edgeCount
                var e = (round * 7919) % ec
                var killed = 0
                for (guard in 0 until ec) {
                    val u = st.baked.edgeU(e)
                    if (!st.baked.edgeDead[e] && u >= first && u < first + count) { w.killEdge(e); if (++killed == 6) break }
                    e = (e + 11) % ec
                }
                // Рождения в растущем теле: нерождённая клетка рядом с рождённой.
                val gFirst = w.bodyFirst(g)
                var made = 0
                for (k in 0 until zygote.count) {
                    val c = gFirst + k
                    if (!w.isUnborn(c)) continue
                    var near = false
                    for (s in st.baked.vertStart[c] until st.baked.vertStart[c + 1]) {
                        val u = st.baked.vertOther[s]
                        if (!st.cellDead[u] && !st.cellUnborn[u]) { near = true; break }
                    }
                    if (near) { w.activate(c); if (++made == 3) break }
                }
                if (w === worlds[1]) births += made
                w.step()
                if (round % 2 == 1) w.addBody(body(4.0f + round * 0.8f, 0f, 6, 5))
                w.step()
            }
            val x = worlds[0].state; val y = worlds[1].state
            // Причина прежней ошибки напрямую: у упаковки по месту ни живой, ни нерождённый треугольник списка не помечен
            // выброшенным, и нерождённых в списке столько же, сколько у полной.
            var unbornInList = 0
            for (t in 0 until y.triCount) {
                val id = y.triId[t]
                val keep = y.baked.triAlive[id] || y.baked.isTriUnborn(id)
                if (keep) assertTrue("круг $round: треугольник $id в списке, но помечен выброшенным",
                    id >= y.triSettled.size || !y.triSettled[id])
                if (y.baked.isTriUnborn(id)) unbornInList++
            }
            var unbornFull = 0
            for (t in 0 until x.triCount) if (x.baked.isTriUnborn(x.triId[t])) unbornFull++
            assertEquals("круг $round: нерождённых треугольников в списке", unbornFull, unbornInList)
            assertEquals("круг $round: живых треугольников", x.baked.liveTriangleCount, y.baked.liveTriangleCount)
            for (i in 0 until x.n) {
                assertEquals("круг $round: x частицы $i", x.px[i].toRawBits(), y.px[i].toRawBits())
                assertEquals("круг $round: y частицы $i", x.py[i].toRawBits(), y.py[i].toRawBits())
            }
        }
        assertTrue("клетки растущего тела не рождались ($births)", births >= 8)
    }
}
