package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ПЕРЕНОС БЛОКОВ ПРИ УПЛОТНЕНИИ = ПОЛНАЯ СБОРКА (задача «без пересборок мира», шаг 3, 30.11.2026; BlockTransfer.kt).
 * После каждого уплотнения раскладка, перенесённая из прежней, сравнивается с полной сборкой initializeConstraintBlocks
 * на том же мире: блоки частиц, наборы швов, прогоны, «в один поток», бодрствующие, места треугольников и состав с
 * порядком живых записей каждого набора. Перенесённая раскраска связей и площадей сверяется с раскраской, посчитанной
 * заново по перенесённому набору. Удаляются тела, на которых перенос может ошибиться: первое тело из нескольких блоков
 * (его набор швов — общий), тело между двумя пулами одиночек (полная сборка склеивает пулы в общие блоки), последнее.
 */
class BlockTransferOracleTest {
    private fun body(x0: Float, y0: Float, cols: Int, rows: Int, bone: Boolean = false): BodyDefinition =
        RustScenes.lattice(cols, rows, x0, y0, bones = if (bone) listOf(IntArray(cols) { it + cols }) else emptyList())

    /** Тело из [k] одиночек без связей — как пул свободных частиц (PhysicsWorld.growFreePool). */
    private fun singles(st: BodyState, x0: Float, y0: Float, k: Int): BodyDefinition {
        val step = 4f * RustScenes.R
        return BodyDefinition(
            x = FloatArray(k) { x0 + (it % 6) * step }, y = FloatArray(k) { y0 + (it / 6) * step },
            radius = FloatArray(k) { RustScenes.R }, isBone = BooleanArray(k), isMuscle = BooleanArray(k),
            linkA = IntArray(0), linkB = IntArray(0), triA = IntArray(0), triB = IntArray(0), triC = IntArray(0),
            triRestArea2 = FloatArray(0), boneClusters = emptyArray(), muscleClusters = emptyArray(), scale = st.body.scale,
        )
    }

    /** Полная сборка на нынешнем состоянии — перенесённая раскладка возвращается на место вместе со ссылками контура. */
    private fun fullLayout(st: BodyState): ConstraintBlocks {
        val inc = st.constraintBlocks!!
        st.constraintBlocks = null
        st.initializeConstraintBlocks()
        val full = st.constraintBlocks!!
        st.constraintBlocks = inc
        st.localBoundary.bend.blockLayout = inc; st.localBoundary.bend.blockIndex = inc.bends
        st.localBoundary.flap.blockLayout = inc; st.localBoundary.flap.blockIndex = inc.flaps
        st.localBoundary.blockLayout = inc; st.localBoundary.blockIndex = inc.edges
        st.parallelPhysicsState = null
        return full
    }

    // Живые записи: выключенные по ходу (связи внутри включённой кости) живой мир из блоков вынул, а полная сборка кладёт
    // все записи списка — перенос держит живой мир (решатель выключенные пропускает).
    private fun dense(d: DenseBlockIndex, b: Int, live: (Int) -> Boolean): List<Int> =
        (d.start[b] until d.start[b] + d.count[b]).map { d.items[it] }.filter { it >= 0 && live(it) }

    private fun linked(index: BlockIndex, b: Int, live: (Int) -> Boolean = { true }): List<Int> {
        val r = ArrayList<Int>()
        var c = index.head[b]
        while (c >= 0) { if (live(c)) r.add(c); c = index.next[c] }
        return r
    }

    /** Раскраска набора [b], посчитанная заново по его записям, — с перенесённой; возвращает, был ли набор раскрашен. */
    private fun colorsMatch(d: DenseBlockIndex, b: Int, n: Int, particles: (Int, IntArray) -> Int, where: String): Boolean {
        if (d.colorStale(b)) return false
        val m = d.count[b]
        val fresh = IntArray(m)
        val live = colorOrder(d.items, d.start[b], m, fresh, 0, LongArray(n), particles)
        assertEquals("$where: живых в раскраске", live, d.colorCount[b])
        val adopted = (0 until live).map { d.colorItems[d.start[b] + it] }
        assertEquals("$where: раскраска", fresh.copyOf(live).toList(), adopted)
        return true
    }

    private fun assertSame(st: BodyState, where: String): Int {
        val a = st.constraintBlocks!!
        val f = fullLayout(st)
        assertEquals("$where: блоков", f.blockCount, a.blockCount)
        assertEquals("$where: первый шов", f.seam, a.seam)
        assertEquals("$where: наборов", f.buckets, a.buckets)
        assertEquals("$where: прогонов", f.bodyRuns, a.bodyRuns)
        assertEquals("$where: кусков", f.bodyLabels, a.bodyLabels)
        for (i in 0 until st.n) assertEquals("$where: блок частицы $i", f.particleBlock[i], a.particleBlock[i])
        for (b in 0..f.blockCount) assertEquals("$where: первая частица блока $b", f.firstParticle[b], a.firstParticle[b])
        for (b in 0 until f.blockCount) {
            assertEquals("$where: шов блока $b", f.seamBucket[b], a.seamBucket[b])
            assertEquals("$where: прогон блока $b", f.bodyRunOf[b], a.bodyRunOf[b])
            assertEquals("$where: один поток блока $b", f.serialBlock[b], a.serialBlock[b])
            assertEquals("$where: бодрствующих в блоке $b", f.awake[b], a.awake[b])
        }
        assertEquals("$where: блоков в один поток", f.serialBlocks, a.serialBlocks)
        val liveCon = { c: Int -> !st.conDead[c] }
        val liveTri = { t: Int -> st.baked.triAlive[st.triId[t]] }
        var colored = 0
        for (b in 0 until f.buckets) {
            assertEquals("$where: связи набора $b", dense(f.links, b, liveCon), dense(a.links, b, liveCon))
            assertEquals("$where: площади набора $b", dense(f.areas, b, liveTri), dense(a.areas, b, liveTri))
            assertEquals("$where: пределы набора $b", linked(f.limits, b, liveCon), linked(a.limits, b, liveCon))
            assertEquals("$where: кости набора $b", linked(f.bones, b), linked(a.bones, b))
            assertEquals("$where: изгибы набора $b", linked(f.bends, b), linked(a.bends, b))
            assertEquals("$where: створки набора $b", linked(f.flaps, b), linked(a.flaps, b))
            assertEquals("$where: места контура набора $b", linked(f.edges, b), linked(a.edges, b))
            assertEquals("$where: у порога набора $b", 0, a.nearCount[b])
            if (st.colorOrderOn) {
                if (colorsMatch(a.links, b, st.n, { c, out -> out[0] = st.conA[c]; out[1] = st.conB[c]; 2 }, "$where: связи набора $b")) colored++
                if (colorsMatch(a.areas, b, st.n, { t, out -> out[0] = st.triA[t]; out[1] = st.triB[t]; out[2] = st.triC[t]; 3 }, "$where: площади набора $b")) colored++
            }
        }
        for (t in 0 until st.triCount) {
            val id = st.triId[t]
            if (st.baked.triAlive[id]) assertEquals("$where: место треугольника $id", f.triangleSlot[id], a.triangleSlot[id])
        }
        return colored
    }

    /** Гибель клетки, разрыв и рождение в теле [id] — правят наборы по ходу тика; потом шаг (раскраска правленых). */
    private fun events(world: PhysicsWorld, id: Int, count: Int, round: Int) {
        val st = world.state
        val first = world.bodyFirst(id)
        val cell = first + (round * 37) % count
        if (!st.cellDead[cell] && !st.cellUnborn[cell]) world.kill(cell)
        val ec = st.baked.edgeCount
        var e = (round * 7919) % ec
        for (guard in 0 until ec) { if (!st.baked.edgeDead[e] && !st.baked.isUnborn(e)) break; e = (e + 1) % ec }
        if (!st.baked.edgeDead[e]) world.killEdge(e)
        world.step()
    }

    @Test fun transferredBlocksEqualFullBuild() {
        val world = PhysicsWorld(PhysicsConfig(), scale = RustScenes.SCALE)
        val st = world.state
        st.quiet = true
        // Первое тело — из нескольких блоков: его набор швов — общий, после его удаления общим становится набор следующего.
        val big = body(0f, 0f, 30, 20)
        val ids = ArrayList<Int>(); val counts = ArrayList<Int>()
        fun add(d: BodyDefinition, born: BooleanArray? = null) { ids.add(world.addBody(d, born)); counts.add(d.count) }
        add(big)
        add(body(2.2f, 0f, 8, 6, bone = true))
        // Пул одиночек (тело без связей, как пул свободных частиц), тело, пул одиночек: удаление тела склеивает пулы.
        add(singles(st, 3f, 3f, 30))
        add(body(4.0f, 0f, 10, 5))
        add(singles(st, 5f, 3f, 30))
        add(body(6.0f, 0f, 24, 22, bone = true))
        // Растущее тело: нерождённые связи остаются в блоках.
        val grow = body(8.5f, 0f, 12, 10)
        add(grow, BooleanArray(grow.count) { it < grow.count / 2 })
        add(body(10.5f, 0f, 9, 7, bone = true))
        // Ещё одно тело из нескольких блоков: после удаления первого у него свой набор швов, не общий.
        add(body(12.5f, 0f, 26, 21))
        repeat(4) { world.step() }
        var colored = 0
        var transfers = 0
        var merged = false
        // Удаляются по очереди: первое из нескольких блоков, тело между пулами, затем последнее и второе.
        val removeOrder = intArrayOf(0, 3, 7, 1)
        for ((round, victim) in removeOrder.withIndex()) {
            for (k in ids.indices) if (k != victim && world.isBodyAlive(ids[k])) events(world, ids[k], counts[k], round * 5 + k)
            // Растущему — рождение клетки рядом с рождённой.
            val g = ids[6]
            if (world.isBodyAlive(g)) {
                val first = world.bodyFirst(g)
                for (k in grow.count / 2 until grow.count) {
                    val c = first + k
                    if (!world.isUnborn(c)) continue
                    var near = false
                    for (s in st.baked.vertStart[c] until st.baked.vertStart[c + 1]) {
                        val u = st.baked.vertOther[s]
                        if (!st.cellDead[u] && !st.cellUnborn[u]) { near = true; break }
                    }
                    if (near) { world.activate(c); break }
                }
            }
            repeat(2) { world.step() }
            world.removeBody(ids[victim])
            if (world.removedParticles > 0) world.compact()
            transfers++
            colored += assertSame(st, "уплотнение $round (удалено тело $victim)")
            if (victim == 3) {
                // Последняя одиночка первого пула и первая второго — теперь в одном блоке.
                val a = world.bodyFirst(ids[2]) + counts[2] - 1; val b = world.bodyFirst(ids[4])
                assertEquals("пулы одиночек подряд", a + 1, b)
                merged = st.constraintBlocks!!.particleBlock[a] == st.constraintBlocks!!.particleBlock[b]
            }
            // Дальше раскладка живёт по ходу тика (края контура — в хвост наборов): сверка — на следующем уплотнении.
            repeat(3) { world.step() }
        }
        assertTrue("уплотнений с переносом не было", transfers == removeOrder.size)
        assertTrue("пулы одиночек вокруг удалённого тела не склеились", merged)
        if (st.colorOrderOn) assertTrue("раскраска не перенесена ни у одного набора ($colored)", colored > 0)
    }
}
