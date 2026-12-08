package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ДОПИСЫВАНИЕ БЛОКОВ = ПОЛНАЯ СБОРКА (задача «без пересборок мира», 28.11.2026). После каждого дописанного тела
 * раскладка, которую ведёт appendConstraintBlocks, сравнивается с полной сборкой initializeConstraintBlocks на том же
 * состоянии: блоки частиц, наборы швов, прогоны, «в один поток», бодрствующие, места треугольников и состав с порядком
 * каждого набора (связи, площади, пределы, кости, изгибы, створки, места контура). Между дописываниями — то, что
 * меняет наборы по ходу тика: шаги, разрывы, гибель клеток, рождения растущего тела.
 */
class BlockAppendOracleTest {
    private fun body(x0: Float, y0: Float, cols: Int, rows: Int, bone: Boolean = false): BodyDefinition =
        RustScenes.lattice(cols, rows, x0, y0, bones = if (bone) listOf(IntArray(cols) { it + cols }) else emptyList())

    /** Полная сборка на нынешнем состоянии — раскладка по месту возвращается на место вместе со ссылками контура. */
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

    // Сверяются только живые записи: погибших с прошлой упаковки полная сборка кладёт в блоки снова, а дописывание —
    // нет (их вынимают при гибели; новый закон 29.11.2026 дописывает блоки и при них). Решатель погибших пропускает.
    private fun dense(d: DenseBlockIndex, b: Int, live: (Int) -> Boolean): List<Int> =
        (d.start[b] until d.start[b] + d.count[b]).map { d.items[it] }.filter { it >= 0 && live(it) }

    private fun linked(index: BlockIndex, b: Int, live: (Int) -> Boolean = { true }): List<Int> {
        val r = ArrayList<Int>()
        var c = index.head[b]
        while (c >= 0) { if (live(c)) r.add(c); c = index.next[c] }
        return r
    }

    private fun assertSame(st: BodyState, where: String) {
        val a = st.constraintBlocks!!
        val f = fullLayout(st)
        assertEquals("$where: блоков", f.blockCount, a.blockCount)
        assertEquals("$where: первый шов", f.seam, a.seam)
        assertEquals("$where: наборов", f.buckets, a.buckets)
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
        for (b in 0 until f.buckets) {
            assertEquals("$where: связи набора $b", dense(f.links, b, liveCon), dense(a.links, b, liveCon))
            assertEquals("$where: площади набора $b", dense(f.areas, b, liveTri), dense(a.areas, b, liveTri))
            assertEquals("$where: пределы набора $b", linked(f.limits, b, liveCon), linked(a.limits, b, liveCon))
            assertEquals("$where: кости набора $b", linked(f.bones, b), linked(a.bones, b))
            assertEquals("$where: изгибы набора $b", linked(f.bends, b), linked(a.bends, b))
            assertEquals("$where: створки набора $b", linked(f.flaps, b), linked(a.flaps, b))
            assertEquals("$where: места контура набора $b", linked(f.edges, b), linked(a.edges, b))
        }
        for (t in 0 until st.triCount) {
            val id = st.triId[t]
            if (st.baked.triAlive[id]) assertEquals("$where: место треугольника $id", f.triangleSlot[id], a.triangleSlot[id])
        }
    }

    @Test fun appendedBlocksEqualFullBuild() {
        val world = PhysicsWorld(PhysicsConfig(), scale = RustScenes.SCALE)
        val st = world.state
        st.quiet = true
        // Растущее тело (первая половина клеток рождена): пока оно растёт, упаковка идёт на каждом тике с разрывом,
        // и к дописыванию очередь разрывов пуста — путь по месту.
        val grow = body(0f, 0f, 24, 22)
        val born = BooleanArray(grow.count) { it < grow.count / 2 }
        val growId = world.addBody(grow, born)
        world.addBody(body(1.2f, 0f, 8, 6, bone = true))
        var incremental = 0
        var deadRounds = 0
        for (round in 0 until 14) {
            repeat(2) { world.step() }
            // Гибель клетки и разрыв — правят наборы по ходу тика (края контура, изгибы, пределы — в хвост).
            val first = world.bodyFirst(growId)
            val cell = first + (round * 37) % (grow.count / 2)
            if (!st.cellDead[cell]) world.kill(cell)
            val ec = st.baked.edgeCount
            var e = (round * 7919) % ec
            for (guard in 0 until ec) { if (!st.baked.edgeDead[e]) break; e = (e + 1) % ec }
            if (!st.baked.edgeDead[e]) world.killEdge(e)
            world.step()
            // Рождение: нерождённая клетка рядом с рождённой.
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
            world.step()
            // Через круг — разрыв прямо перед новым телом: в списках погибшие этого тика (очередь разрывов не пуста).
            if (round % 2 == 1) {
                val ec2 = st.baked.edgeCount
                var e2 = (round * 104729) % ec2
                for (guard in 0 until ec2) { if (!st.baked.edgeDead[e2]) break; e2 = (e2 + 1) % ec2 }
                if (!st.baked.edgeDead[e2]) world.killEdge(e2)
                // Контур — до нового тела, как у killCell: иначе его обновит рождение свободной частицы уже после
                // дописывания, и края допишутся в хвост наборов (так и задумано по ходу тика, но с полной сборкой
                // порядок тогда не сверить).
                st.refreshSurface()
            }
            // С погибшими в списках до нового закона (29.11.2026) дописывание шло полной сборкой; теперь дописывается всегда.
            val withDead = st.tearQueueN > 0 || st.baked.trianglesGone > 0
            // Тела разного размера: мелкие (один блок), крупные (несколько блоков и свой набор швов), с костью.
            val cols = if (round % 3 == 0) 30 else 6 + round
            val rows = if (round % 3 == 0) 20 else 5
            world.addBody(body(2.5f + round * 0.9f, 1.5f, cols, rows, bone = round % 2 == 1))
            if (withDead) deadRounds++ else incremental++
            assertSame(st, "круг $round")
            // Свободные частицы: пул растёт телом-пулом из одиночек — они продолжают последний блок одиночек.
            repeat(40) { world.addFree(3f + round * 0.9f + it * 0.05f, 3f, RustScenes.R) }
            assertSame(st, "круг $round, свободные")
        }
        assertTrue("дописывание без погибших в списках не пройдено ни разу ($incremental)", incremental >= 1)
        assertTrue("дописывание при погибших в списках не пройдено ни разу ($deadRounds)", deadRounds >= 1)
    }

    /**
     * Первое тело мира без треугольников (верёвка — решётка в один ряд), потом тело с треугольниками. При сборке наборы
     * площадей пусты, а порядок по цветам включён: дописанному телу нужно место под раскраску площадей. До 29.11.2026
     * дописывание его не заводило, и решатель падал в coloredAreas на первом же тике (стенды prim/rope12-vs-disc6,
     * xgeo/thin/rope20: 78 сцен каталога).
     */
    @Test fun trianglesAfterRopeFirstBody() {
        val world = PhysicsWorld(PhysicsConfig(), scale = RustScenes.SCALE)
        val st = world.state
        st.quiet = true
        world.addBody(body(0f, 0f, 12, 1))
        assertEquals("у верёвки нет треугольников", 0, st.triCount)
        world.addBody(body(0.6f, 0.2f, 6, 5))
        assertTrue("у второго тела есть треугольники", st.triCount > 0)
        assertSame(st, "после тела с треугольниками")
        repeat(5) { world.step() }
        val a = st.constraintBlocks!!
        if (st.colorOrderOn) assertTrue("место под раскраску площадей", a.areas.colorItems.size >= a.areas.items.size)
        assertSame(st, "после шагов")
    }
}
