package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * ХВОСТ СПИСКОВ И ОКНО КОРОТКИХ МАССИВОВ В RUST (починка упаковки по месту 29.11.2026, коммит eaf60b63 основной сессии):
 * обе сцены `PackingTailOracleTest` — на паре миров Kotlin и Rust, со сверкой отпечатков на каждом тике. Отпечаток
 * сравнивает выдержку пластики (conHold, triHold), возраст и цель дорастания и волокно по позициям живых списков, так
 * что значения, которые новое тело наследует из хвоста, сверяются сразу после дописывания. Выдержка и цели дорастания
 * переписываются одинаково в обоих мирах (в Rust — тестовыми операциями RustWorld). Kotlin сверяет «по месту = полная»
 * в PackingTailOracleTest — вместе это «Rust по месту = Kotlin по месту = полная упаковка». Третья проверка — обе
 * стороны с полной упаковкой на каждом тике (forceFullPacking): крючок Rust повторяет прежний путь Kotlin.
 */
class RustPackingTailParityTest {
    @Before
    fun needLibrary() {
        assumeTrue("нет библиотеки физики Rust: ${RustPhysics.loadError}", RustPhysics.available)
    }

    private fun body(x0: Float, y0: Float, cols: Int, rows: Int): BodyDefinition = RustScenes.lattice(cols, rows, x0, y0)

    /** Выдержка живых записей — значением от ребра и номера треугольника, одинаково в обоих мирах. */
    private fun stamp(p: RustScenes.Pair, salt: Int) {
        val st = p.k.state
        for (c in 0 until st.conCount) {
            val e = st.conEdge[c]
            if (c < st.conHold.size && !st.baked.edgeDead[e]) {
                val v = (e * 7 + salt) % 60 + 1
                st.conHold[c] = v.toByte(); p.r.setConHold(c, v)
            }
        }
        for (t in 0 until st.triCount) {
            val id = st.triId[t]
            if (t < st.triHold.size && st.baked.triAlive[id]) {
                val v = (id * 5 + salt) % 60 + 1
                st.triHold[t] = v.toByte(); p.r.setTriHold(t, v)
            }
        }
        p.check("выдержка переписана ($salt)")
    }

    /** Разрыв ребра тела [body] (первое живое от [from] с шагом [step]) — в обоих мирах. */
    private fun tearIn(p: RustScenes.Pair, body: Int, from: Int, step: Int): Boolean {
        val st = p.k.state
        val first = p.k.bodyFirst(body); val count = p.k.bodyCount(body)
        val ec = st.baked.edgeCount
        var e = from % ec
        for (guard in 0 until ec) {
            val u = st.baked.edgeU(e)
            if (!st.baked.edgeDead[e] && u >= first && u < first + count) {
                p.k.killEdge(e); p.r.killEdgeNow(e)
                return true
            }
            e = (e + step) % ec
        }
        return false
    }

    private fun tailScene(p: RustScenes.Pair, full: Boolean) {
        val st = p.k.state
        if (full) { st.forceFullPacking = true; p.r.setForceFullPacking(true) }
        // Растущее тело: пока оно есть, упаковка идёт на каждом тике с разрывом. Разрывы и гибель — в целом теле A.
        val grow = body(0f, 0f, 12, 10)
        val born = BooleanArray(grow.count) { it < grow.count / 2 }
        p.k.addBody(grow, born); p.r.addBody(grow, born)
        val bodyA = body(1.6f, 0f, 14, 10)
        val a = p.k.addBody(bodyA); p.r.addBody(bodyA)
        val third = body(3.0f, 0f, 9, 7)
        p.k.addBody(third); p.r.addBody(third)
        p.check("начало")
        repeat(3) { p.step("начало") }
        assertTrue("выдержка пластики не заведена — тесту нечего сверять", st.conHold.isNotEmpty())
        var deferredSeen = 0
        for (round in 0 until 8) {
            val first = p.k.bodyFirst(a); val count = p.k.bodyCount(a)
            val cell = first + (round * 29) % count
            if (!st.cellDead[cell]) { p.k.kill(cell); p.r.kill(cell) }
            tearIn(p, a, round * 104729, 1)
            p.step("круг $round, разрыв")
            stamp(p, round)
            p.step("круг $round")
            stamp(p, round + 11)
            if (st.deferredDeadCons > 0) deferredSeen++
            val def = body(4.4f + round * 1.2f, 0f, 7 + round % 3, 6)
            p.k.addBody(def); p.r.addBody(def)
            p.check("круг $round: после нового тела")
            repeat(2) { p.step("круг $round, после нового тела") }
        }
        if (full) assertTrue("при полной упаковке отложенных записей быть не должно ($deferredSeen)", deferredSeen == 0)
        else assertTrue("упаковка по месту ни разу не отложила записи ($deferredSeen)", deferredSeen >= 4)
    }

    @Test fun tailInheritedByNewBodyMatches() {
        RustScenes.Pair(contacts = true).use { tailScene(it, full = false) }
    }

    @Test fun forcedFullPackingMatches() {
        RustScenes.Pair(contacts = true).use { tailScene(it, full = true) }
    }

    /** Окно коротких массивов: после нового тела conGrowTarget короче списка, и упаковка в нём обязана быть полной. */
    @Test fun shortGrowthArraysAfterNewBodyMatch() {
        RustScenes.Pair(contacts = true).use { p ->
            val st = p.k.state
            val defA = body(0f, 0f, 14, 10)
            val a = p.k.addBody(defA); p.r.addBody(defA)
            val mid = body(1.6f, 0f, 9, 7)
            p.k.addBody(mid); p.r.addBody(mid)
            val defG = body(3.0f, 0f, 12, 10)
            val g = p.k.addBody(defG); p.r.addBody(defG)
            p.check("начало")
            repeat(3) { p.step("начало") }
            var shortSeen = 0
            for (round in 0 until 6) {
                // Как startLinkGrowth: длина — по числу связей описания (рабочие списки Kotlin — с запасом ёмкости).
                if (st.conGrowTarget.size < st.body.linkCount) st.conGrowTarget = st.conGrowTarget.copyOf(st.body.linkCount)
                val size = st.conGrowTarget.size
                // Та же длина у Rust (от неё зависит окно): запись своего же значения на место 0.
                p.r.setConGrowTarget(0, size, st.conGrowTarget[0])
                val first = p.k.bodyFirst(g); val count = p.k.bodyCount(g)
                for (c in 0 until st.conCount) {
                    val i = st.conA[c]
                    if (i >= first && i < first + count && !st.baked.edgeDead[st.conEdge[c]]) {
                        val v = st.conRest[c] * 1.01f + (st.conEdge[c] % 7) * 1e-4f
                        st.conGrowTarget[c] = v; p.r.setConGrowTarget(c, size, v)
                    }
                }
                p.check("круг $round: цели дорастания")
                val def = body(4.6f + round * 1.2f, 0f, 7, 6)
                p.k.addBody(def); p.r.addBody(def)
                if (st.auxListsShort()) shortSeen++
                // Разрывов хватает на порог упаковки (1/64 списка) — она идёт на этом же тике.
                var killed = 0
                var from = round * 104729
                while (killed < 24 && tearIn(p, a, from, 7)) { killed++; from += 7 }
                p.step("круг $round, 24 разрыва")
                repeat(2) { p.step("круг $round") }
            }
            assertTrue("окно коротких массивов ни разу не открылось ($shortSeen)", shortSeen >= 4)
        }
    }
}
