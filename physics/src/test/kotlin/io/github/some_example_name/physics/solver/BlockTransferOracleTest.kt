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
    /** Уплотнений, на которых сверка множителей мышц была содержательной. */
    private var scaled = 0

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

    /** Контур с нуля по нынешнему миру — как rebuildDerived при загрузке снимка. */
    private fun freshContour(st: BodyState): LocalBoundaryConstraints {
        val lb = LocalBoundaryConstraints(st.body, st.baked, st.boneOf)
        val vs = st.baked.vertStart; val ve = st.baked.vertEdge; val use = st.baked.triUse; val dead = st.baked.edgeDead
        for (v in 0 until st.n) {
            var surface = false
            for (s in vs[v] until vs[v + 1]) { val e = ve[s]; if (!dead[e] && use[e] <= 1) { surface = true; break } }
            if (surface) lb.updateVertex(v)
        }
        return lb
    }

    private fun pairs(p: VertexPairs): List<String> = (0 until p.count).map { "${p.owner[it]}:${p.a[it]}-${p.b[it]}/${p.rest[it]}" }

    /** Перенесённый контур = контур с нуля: места, изгибы и створки — поэлементно и в том же порядке. */
    private fun assertSameContour(st: BodyState, where: String) {
        val t = st.localBoundary; val f = freshContour(st)
        assertEquals("$where: мест контура", f.count, t.count)
        for (k in 0 until f.count) {
            assertEquals("$where: место контура $k", "${f.a[k]}-${f.b[k]}/${f.opposite[k]}/${f.orientation[k]}",
                "${t.a[k]}-${t.b[k]}/${t.opposite[k]}/${t.orientation[k]}")
        }
        assertEquals("$where: изгибы", pairs(f.bend), pairs(t.bend))
        assertEquals("$where: створки", pairs(f.flap), pairs(t.flap))
        assertEquals("$where: массивы контура мира", f.count, st.boundCount)
        assertEquals("$where: изгибов мира", f.bend.count, st.bendCount)
    }

    /**
     * Множители мышц, мягкость и волокно, переехавшие со связями и треугольниками (без пересчёта), = пересчёт с нуля
     * (recomputeCellScales). Только если мир не ждёт полного пересчёта сам (cellScalesDirty — после нового тела до шага):
     * тогда его сделает шаг. Возвращает, было ли что сверять (хоть один множитель не 1).
     */
    private fun assertSameScales(st: BodyState, where: String): Boolean {
        assertEquals("$where: плавность множителей между тиками пуста", 0, st.lerpEdgeN + st.lerpTriN)
        // Мир ждёт полного пересчёта (новое тело до шага): признак или действующие множители не по числу частиц.
        if (st.cellScalesDirty || st.cellScaleEff.size != st.n) return false
        val con = st.conCellScale.copyOf(st.conCount); val tri = st.triCellScale.copyOf(st.triCount)
        val cs = st.conSoftness.copyOf(st.conCount); val ts = st.triSoftness.copyOf(st.triCount)
        val fib = if (st.fibersOn) st.conFiberC2.copyOf(st.conCount) else FloatArray(0)
        val eff = st.cellScaleEff.copyOf(); val src = st.cellScaleSrc.copyOf()
        st.recomputeCellScales()
        assertEquals("$where: действующие множители клеток", st.cellScaleEff.toList(), eff.toList())
        assertEquals("$where: источники множителей", st.cellScaleSrc.toList(), src.toList())
        // Сверяются живые записи: у погибшей связи значение пересчёт пишет, а решатель её не читает.
        for (c in 0 until st.conCount) if (!st.conDead[c]) {
            assertEquals("$where: множитель связи $c", st.conCellScale[c], con[c])
            assertEquals("$where: мягкость связи $c", st.conSoftness[c], cs[c])
            if (st.fibersOn) assertEquals("$where: волокно связи $c", st.conFiberC2[c], fib[c])
        }
        for (t in 0 until st.triCount) if (st.baked.triAlive[st.triId[t]]) {
            assertEquals("$where: множитель треугольника $t", st.triCellScale[t], tri[t])
            assertEquals("$where: мягкость треугольника $t", st.triSoftness[t], ts[t])
        }
        return con.any { it != 1f } || tri.any { it != 1f }
    }

    /**
     * Граница и сухожилие, переехавшие со связями, = расчёт по топологии и мышцам; общий список пределов контура после
     * перенумерации и отбора = пересборка (rebuildBoundaryLinkLimits) — состав и порядок.
     */
    private fun assertSameLimits(st: BodyState, where: String) {
        val use = st.baked.triUse
        for (c in 0 until st.conCount) {
            assertEquals("$where: граница связи $c", !st.baked.edgeDead[st.conEdge[c]] && use[st.conEdge[c]] <= 1, st.conBoundary[c])
            assertEquals("$where: сухожилие связи $c", (st.muscleOf[st.conA[c]] >= 0) != (st.muscleOf[st.conB[c]] >= 0), st.conTendon[c])
        }
        val l = st.boundaryLinkLimits
        val moved = l.ids.copyOf(l.count).toList()
        st.rebuildBoundaryLinkLimits()
        assertEquals("$where: общий список пределов контура", l.ids.copyOf(l.count).toList(), moved)
    }

    /** Поверхность, сдвинутая на месте (LocalSurface.compactInPlace), = поверхность с нуля: по клетке и живые части строк. */
    private fun assertSameSurface(st: BodyState, where: String) {
        val a = st.localSurface
        val f = LocalSurface(st.body, st.baked, st.boneOf, st.cellDead, st.radius, CONTACT_SCALE, st.config.contacts.CONTACT_SEAL,
            PROBE_ANGLE_EPS, st.isFree.copyOf(), st.probe.copyOf(), st.probeOn)
        for (v in 0 until st.n) f.update(v)
        for (v in 0 until st.n) {
            assertEquals("$where: начало строки $v", f.start[v], a.start[v])
            assertEquals("$where: смежность $v", f.adj.copyOfRange(f.start[v], f.adjEnd[v]).toList(), a.adj.copyOfRange(a.start[v], a.adjEnd[v]).toList())
            assertEquals("$where: контур $v", f.boundary.copyOfRange(f.start[v], f.boundaryEnd[v]).toList(), a.boundary.copyOfRange(a.start[v], a.boundaryEnd[v]).toList())
            assertEquals("$where: напротив $v", f.opposite.copyOfRange(f.start[v], f.boundaryEnd[v]).toList(), a.opposite.copyOfRange(a.start[v], a.boundaryEnd[v]).toList())
            assertEquals("$where: радиус $v", f.radius[v], a.radius[v])
            assertEquals("$where: активна $v", f.active[v], a.active[v])
        }
    }

    private fun assertSame(st: BodyState, where: String): Int {
        assertSameContour(st, where)
        assertSameSurface(st, where)
        assertSameLimits(st, where)
        if (assertSameScales(st, where)) scaled++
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

    /**
     * Перенос = полная сборка и по касаниям: два одинаковых мира, первый уплотняется переносом (compact), второй — полной
     * сборкой производного (запись снимка уплотняет канонически). Разделы отпечатка мира (RustDigest) у них обязаны совпасть,
     * кроме блоков решателя — их в отпечатке нет. Без этой сверки облегчённая перестройка касаний читала «связаны ли» по
     * чужим строкам, и пары покоя расходились (30.11.2026, поймал только отпечаток стенда событий).
     */
    @Test fun transferMatchesCanonicalCompaction() {
        fun world(): PhysicsWorld = PhysicsWorld(PhysicsConfig(), scale = RustScenes.SCALE).also { it.state.quiet = true }
        val a = world(); val b = world()
        val idsA = ArrayList<Int>(); val idsB = ArrayList<Int>()
        fun both(d: BodyDefinition) { idsA.add(a.addBody(d)); idsB.add(b.addBody(d)) }
        both(body(0f, 0f, 20, 14, bone = true)); both(body(1.6f, 0f, 10, 8)); both(body(2.9f, 0f, 12, 9, bone = true))
        both(body(4.4f, 0f, 9, 7))
        for (w in listOf(a, b)) {
            val f = w.bodyFirst(1)
            for (j in 0 until 80 step 3) w.setCellScale(f + j, 0.8f)
        }
        var checked = 0
        for (round in 0 until 3) {
            for (w in listOf(a, b)) {
                repeat(3) { w.step() }
                val ec = w.state.baked.edgeCount
                var e = (round * 7919 + 13) % ec
                for (guard in 0 until ec) { if (!w.state.baked.edgeDead[e]) break; e = (e + 1) % ec }
                if (!w.state.baked.edgeDead[e]) w.killEdge(e)
                w.step()
            }
            val victim = round
            a.removeBody(idsA[victim]); if (a.removedParticles > 0) a.compact()
            b.removeBody(idsB[victim]); b.write(java.io.DataOutputStream(java.io.ByteArrayOutputStream()))
            val sa = RustDigest.sections(RustDigest.of(a.state)); val sb = RustDigest.sections(RustDigest.of(b.state))
            assertEquals("круг $round: разделы отпечатка", sb.keys, sa.keys)
            // В «counts» последнее число — structureVersion: номер правки для ленивых пересборок, а не состояние; запись
            // снимка поднимает его лишний раз. Остальное в разделе — живые длины и счётчики мира — сверяется.
            fun ints(x: ByteArray) = java.nio.ByteBuffer.wrap(x).let { bb -> IntArray(x.size / 4) { bb.int }.toList() }
            assertEquals("круг $round: счётчики мира", ints(sb["counts"]!!).dropLast(1), ints(sa["counts"]!!).dropLast(1))
            // В «misc» предпоследнее — contactsVersion (снимок structureVersion при обновлении касаний; решатель смотрит
            // только, равен ли он structureVersion), последний байт — contactsStale.
            val ma = sa["misc"]!!; val mb = sb["misc"]!!
            assertTrue("круг $round: misc без версии касаний", ma.size == mb.size &&
                ma.copyOfRange(0, ma.size - 5).contentEquals(mb.copyOfRange(0, mb.size - 5)) && ma.last() == mb.last())
            assertEquals("круг $round: касания свежи относительно структуры", b.state.contactsVersion == b.state.structureVersion,
                a.state.contactsVersion == a.state.structureVersion)
            val differ = sb.keys.filter { it != "counts" && it != "misc" && !sb[it]!!.contentEquals(sa[it]!!) }
            assertEquals("круг $round: разделы, разошедшиеся после переноса и после полной сборки", emptyList<String>(), differ)
            checked++
            repeat(2) { a.step(); b.step() }
        }
        assertEquals("уплотнений сверено", 3, checked)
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
        // Мышцы клеток, мягкость и волокно: множителям связей и треугольников есть что переносить при уплотнении.
        for (k in intArrayOf(1, 5, 8)) {
            val f = world.bodyFirst(ids[k])
            for (j in 0 until counts[k] step 3) { world.setCellScale(f + j, 0.75f); world.setSoftness(f + j, 1.6f) }
            for (j in 0 until counts[k] step 2) world.setCellFiber(f + j, 1f, 0f)
        }
        repeat(4) { world.step() }
        var colored = 0
        var transfers = 0
        var merged = false
        // Удаляются по очереди: первое из нескольких блоков, тело между пулами, затем последнее, второе и пул одиночек.
        val removeOrder = intArrayOf(0, 3, 7, 1, 4)
        var sprouted = 0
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
            if (counts[victim] == 30) {
                // Пул одиночек: связей нет, разрывов при удалении нет, и упаковка тика список пределов перед переносом не
                // выравнивает. Растущее тело прямо перед ним кладёт в общий список все граничные связи, и нерождённые
                // (лишние), — перенос обязан отобрать их, как пересборка. В нём ровно столько клеток, сколько в пуле: после
                // уплотнения частиц столько же, сколько до нового тела, и действующие множители клеток, не пересчитанные
                // после него, совпали бы с миром по длине — перенос обязан оставить их ждать пересчёта (ошибка 069c2f46).
                val sprout = body(14f + round * 1.5f, 3f, 6, 5)
                assertEquals("растущее тело — с пул одиночек", counts[victim], sprout.count)
                add(sprout, BooleanArray(sprout.count) { it < sprout.count / 2 })
                sprouted++
            }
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
        assertTrue("множители мышц при уплотнении не сверены ни разу ($scaled)", scaled > 0)
        assertEquals("уплотнение после нового тела без разрывов (пул одиночек)", 1, sprouted)
        if (st.colorOrderOn) assertTrue("раскраска не перенесена ни у одного набора ($colored)", colored > 0)
    }
}
