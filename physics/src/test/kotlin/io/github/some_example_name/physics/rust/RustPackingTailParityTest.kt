package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * ОТЛОЖЕННЫЕ ЗАПИСИ, НОВОЕ ТЕЛО И ОКНО КОРОТКИХ МАССИВОВ В RUST: сцены `PackingTailOracleTest` — на паре миров Kotlin и
 * Rust, со сверкой отпечатков на каждом тике. Отпечаток сравнивает выдержку пластики (conHold, triHold), возраст и цель
 * дорастания и волокно по позициям живых списков, так что значения записей нового тела сверяются сразу после
 * дописывания. Выдержка и цели дорастания переписываются одинаково в обоих мирах (в Rust — тестовыми операциями
 * RustWorld). Вторая проверка — обе стороны с полной упаковкой на каждом тике (forceFullPacking).
 *
 * С закона нового тела (01.12.2026, Kotlin 3327ab22) тело дописывается за всеми записями, в том числе отложенными
 * мёртвыми, и начинает со значений по умолчанию (выдержка 0, возраст и цель дорастания 0, волокно 1); прежде (29.11–01.12)
 * перед ним шла перенумерация, и оно наследовало значения прежних хозяев мест (хвост списков). Сцены те же — сверяют
 * теперь умолчания.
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

    /**
     * ОТРАВИТЬ ХВОСТЫ перед новым телом (закон нового тела 01.12.2026, как в PackingTailOracleTest Kotlin): места за живой
     * длиной списков — выдержка 77, цель дорастания 9.9 — одинаково в обоих мирах (в Rust — тестовыми операциями, в
     * пределах его длины массивов). Новое тело встаёт на эти места и обязано написать свои значения по умолчанию; без
     * отравления там и так нули, и пропуск записи умолчаний сверка не видела (мутант 01.12: 0 упавших из 39).
     */
    private fun poisonTails(p: RustScenes.Pair) {
        val st = p.k.state
        for (c in st.conCount until st.conHold.size) { st.conHold[c] = 77; p.r.setConHold(c, 77) }
        for (t in st.triCount until st.triHold.size) { st.triHold[t] = 77; p.r.setTriHold(t, 77) }
        val size = st.conGrowTarget.size
        for (c in st.conCount until size) { st.conGrowTarget[c] = 9.9f; p.r.setConGrowTarget(c, size, 9.9f) }
        for (c in st.conCount until st.conGrowAge.size) { st.conGrowAge[c] = 77; p.r.setConGrowAge(c, 77) }
        for (c in st.conCount until st.conFiberC2.size) { st.conFiberC2[c] = 0.37f; p.r.setConFiber(c, 0.37f) }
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
        // Волокно у части клеток тела A — массив волокна связей заведён, и новое тело обязано писать в него умолчание 1.
        val fa = p.k.bodyFirst(a)
        for (k in 0 until 12) { p.k.setCellFiber(fa + k, 1f, 0f); p.r.setCellFiber(fa + k, 1f, 0f) }
        p.check("начало")
        repeat(3) { p.step("начало") }
        assertTrue("выдержка пластики не заведена — тесту нечего сверять", st.conHold.isNotEmpty())
        // Массив волокна заводит шаг мышц (ensureFiberSize), а не задание волокна.
        assertTrue("волокно связей не заведено — умолчанию волокна нечего сверять", st.conFiberC2.isNotEmpty())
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
            poisonTails(p)
            p.k.addBody(def); p.r.addBody(def)
            p.check("круг $round: после нового тела")
            repeat(2) { p.step("круг $round, после нового тела") }
        }
        if (full) assertTrue("при полной упаковке отложенных записей быть не должно ($deferredSeen)", deferredSeen == 0)
        else assertTrue("упаковка по месту ни разу не отложила записи ($deferredSeen)", deferredSeen >= 4)
    }

    @Test fun newBodyAfterInPlacePackingMatches() {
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
                poisonTails(p)
                p.k.addBody(def); p.r.addBody(def)
                p.check("круг $round: после нового тела")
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

    /**
     * НОВОЕ ТЕЛО ЗА ОТЛОЖЕННЫМИ ЗАПИСЯМИ В ОКНЕ КОРОТКИХ МАССИВОВ: после нового тела N массив целей дорастания короче
     * списка (окно), разрывы в теле A — перед N в списке — оставляют погибших (упаковка по месту), и следующее тело M
     * дописывается за ними. До закона 01.12.2026 перед M шла перенумерация и сдвигала записи N из-за длины массива внутрь
     * неё (`moveShortRun`, Kotlin 91491437); теперь записи стоят на местах, а M пишет свои значения по умолчанию в пределах
     * длины массивов. Отпечаток сверяет цели по позициям живых списков сразу после тела.
     */
    @Test fun newBodyAfterDeferredInShortWindowMatches() {
        RustScenes.Pair(contacts = true).use { p ->
            val st = p.k.state
            val defA = body(0f, 0f, 14, 10)
            val a = p.k.addBody(defA); p.r.addBody(defA)
            val defG = body(1.6f, 0f, 12, 10)
            val g = p.k.addBody(defG); p.r.addBody(defG)
            p.check("начало")
            repeat(3) { p.step("начало") }
            var shifted = 0
            for (round in 0 until 4) {
                // Массив — по нынешнему списку (не короче прежнего: тестовая операция Rust массив только растит), цели
                // дорастания связей G — ненулевые, одинаково в обоих мирах.
                val size = maxOf(st.conCount, st.conGrowTarget.size)
                st.conGrowTarget = st.conGrowTarget.copyOf(size)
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
                // Новое тело N: его записи — за длиной массива.
                val defN = body(3.2f + round * 1.4f, 0f, 7, 6)
                poisonTails(p)
                p.k.addBody(defN); p.r.addBody(defN)
                p.check("круг $round: тело N")
                // Разрывы в A — упаковка по месту, погибшие остаются в списках перед N.
                var killed = 0
                var from = round * 104729
                while (killed < 6 && tearIn(p, a, from, 7)) { killed++; from += 7 }
                p.step("круг $round, разрывы")
                if (st.deferredDeadCons > 0 && st.conGrowTarget.size < st.conCount) shifted++
                // Следующее тело — за отложенными записями.
                val defM = body(3.2f + round * 1.4f, 1.2f, 6, 5)
                poisonTails(p)
                p.k.addBody(defM); p.r.addBody(defM)
                p.check("круг $round: после нового тела за отложенными")
                repeat(2) { p.step("круг $round") }
            }
            assertTrue("новое тело ни разу не встало за отложенными записями в окне коротких массивов ($shifted)", shifted >= 2)
        }
    }

    /**
     * ДОПИСАННОЕ РАСТУЩЕЕ ТЕЛО (сцена `PackingTailOracleTest.appendedGrowingBodyKeepsUnbornTriangles`, Kotlin 91491437):
     * зигота, почти все клетки не рождены; разрывы в соседнем теле, рождения в растущем и новые тела — на паре миров.
     * Треугольники нерождённых клеток умирают как нерождённые и из рабочего списка не выбывают; до починки они попадали
     * в выбывшие, упаковка по месту отмечала их выброшенными, и повтор падал в хвосте упаковки (`record_tail_tris`, с
     * закона нового тела 01.12.2026 его нет).
     */
    @Test fun appendedGrowingBodyKeepsUnbornTriangles() {
        RustScenes.Pair(contacts = true).use { p ->
            val st = p.k.state
            val defA = body(0f, 0f, 14, 10)
            val a = p.k.addBody(defA); p.r.addBody(defA)
            repeat(2) { p.step("начало") }
            val zygote = body(2.0f, 0f, 10, 8)
            val born = BooleanArray(zygote.count).also { it[zygote.count / 2] = true }
            val g = p.k.addBody(zygote, born); p.r.addBody(zygote, born)
            p.check("зигота")
            var births = 0
            for (round in 0 until 8) {
                // Разрывы в теле A — упаковка идёт на этом же тике.
                val first = p.k.bodyFirst(a); val count = p.k.bodyCount(a)
                val ec = st.baked.edgeCount
                var e = (round * 7919) % ec
                var killed = 0
                for (guard in 0 until ec) {
                    val u = st.baked.edgeU(e)
                    if (!st.baked.edgeDead[e] && u >= first && u < first + count) {
                        p.k.killEdge(e); p.r.killEdgeNow(e)
                        if (++killed == 6) break
                    }
                    e = (e + 11) % ec
                }
                // Рождения в растущем теле: нерождённая клетка рядом с рождённой.
                val gFirst = p.k.bodyFirst(g)
                var made = 0
                for (k in 0 until zygote.count) {
                    val c = gFirst + k
                    if (!p.k.isUnborn(c)) continue
                    var near = false
                    for (s in st.baked.vertStart[c] until st.baked.vertStart[c + 1]) {
                        val u = st.baked.vertOther[s]
                        if (!st.cellDead[u] && !st.cellUnborn[u]) { near = true; break }
                    }
                    if (near) { p.k.activate(c); p.r.activate(c); if (++made == 3) break }
                }
                births += made
                p.step("круг $round")
                if (round % 2 == 1) {
                    val def = body(4.0f + round * 0.8f, 0f, 6, 5)
                    poisonTails(p)
                    p.k.addBody(def); p.r.addBody(def)
                    p.check("круг $round: новое тело")
                }
                p.step("круг $round, после")
            }
            assertTrue("клетки растущего тела не рождались ($births)", births >= 8)
        }
    }
}
