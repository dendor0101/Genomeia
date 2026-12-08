package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * УПЛОТНЕНИЕ ПЕРЕНОСОМ: KOTLIN = RUST (закон «всё локально», шаг 3, 30.11.2026; BlockTransfer.kt и block_transfer.rs).
 * Сцена BlockTransferOracleTest — тела, на которых перенос может ошибиться: первое тело из нескольких блоков (его набор
 * швов — общий), тело между двумя пулами одиночек (после него пулы склеиваются в общие блоки), растущее тело, кости;
 * мышцы клеток, мягкость и волокно (множители едут с записями, без пересчёта); новое тело прямо перед уплотнением, без
 * шага (действующие множители ждут пересчёта, волокно короче описания). Отпечаток сверяется после каждого уплотнения и
 * каждого тика, в конце — снимок (запись — каноническим путём) и тики после него. В одном потоке и с воркерами Rust.
 */
class RustBlockTransferParityTest {
    @Before
    fun needLibrary() {
        assumeTrue("нет библиотеки физики Rust: ${RustPhysics.loadError}", RustPhysics.available)
    }

    private fun body(x0: Float, y0: Float, cols: Int, rows: Int, bone: Boolean = false): BodyDefinition =
        RustScenes.lattice(cols, rows, x0, y0, bones = if (bone) listOf(IntArray(cols) { it + cols }) else emptyList())

    /** Тело из [k] одиночек без связей — как пул свободных частиц. */
    private fun singles(scale: Float, x0: Float, y0: Float, k: Int): BodyDefinition {
        val step = 4f * RustScenes.R
        return BodyDefinition(
            x = FloatArray(k) { x0 + (it % 6) * step }, y = FloatArray(k) { y0 + (it / 6) * step },
            radius = FloatArray(k) { RustScenes.R }, isBone = BooleanArray(k), isMuscle = BooleanArray(k),
            linkA = IntArray(0), linkB = IntArray(0), triA = IntArray(0), triB = IntArray(0), triC = IntArray(0),
            triRestArea2 = FloatArray(0), boneClusters = emptyArray(), muscleClusters = emptyArray(), scale = scale,
        )
    }

    /** Гибель клетки и разрыв ребра в теле [id] — в обоих мирах; потом шаг [step] (наборы правятся по ходу тика). */
    private fun events(p: RustScenes.Pair, id: Int, count: Int, round: Int, label: String, step: (String) -> Unit) {
        val st = p.k.state
        val first = p.k.bodyFirst(id)
        assertEquals("$label: начало тела $id", first, p.r.bodyFirst(id))
        val cell = first + (round * 37) % count
        if (!st.cellDead[cell] && !st.cellUnborn[cell]) { p.k.kill(cell); p.r.kill(cell) }
        val ec = st.baked.edgeCount
        var e = (round * 7919) % ec
        for (guard in 0 until ec) { if (!st.baked.edgeDead[e] && !st.baked.isUnborn(e)) break; e = (e + 1) % ec }
        if (!st.baked.edgeDead[e]) { p.k.killEdge(e); p.r.killEdgeNow(e) }
        step("$label: события тела $id")
    }

    /** [islands] — сцена обязана идти островами (тела порознь — каждое свой остров): иначе она не про них. */
    private fun scene(config: PhysicsConfig, label: String, islands: Boolean = false) {
        RustScenes.Pair(config, contacts = true).use { p ->
            val st = p.k.state
            val key = p.k.materialKey()
            var islandTicks = 0
            var ticks = 0
            fun step(what: String) {
                p.step(what)
                ticks++
                if (st.islandsLastTick > 0) islandTicks++
            }
            val ids = ArrayList<Int>(); val counts = ArrayList<Int>()
            fun add(d: BodyDefinition, born: BooleanArray? = null) {
                val a = p.k.addBody(d, born); val b = p.r.addBody(d, born)
                assertEquals("$label: номер тела", a, b)
                ids.add(a); counts.add(d.count)
            }
            add(body(0f, 0f, 30, 20))
            add(body(2.2f, 0f, 8, 6, bone = true))
            add(singles(st.body.scale, 3f, 3f, 30))
            add(body(4.0f, 0f, 10, 5))
            add(singles(st.body.scale, 5f, 3f, 30))
            add(body(6.0f, 0f, 24, 22, bone = true))
            val grow = body(8.5f, 0f, 12, 10)
            add(grow, BooleanArray(grow.count) { it < grow.count / 2 })
            add(body(10.5f, 0f, 9, 7, bone = true))
            add(body(12.5f, 0f, 26, 21))
            for (k in intArrayOf(1, 5, 8)) {
                val f = p.k.bodyFirst(ids[k])
                for (j in 0 until counts[k] step 3) {
                    p.k.setCellScale(f + j, 0.75f); p.r.setCellScale(f + j, 0.75f)
                    p.k.setSoftness(f + j, 1.6f); p.r.setSoftness(f + j, 1.6f)
                }
                for (j in 0 until counts[k] step 2) { p.k.setCellFiber(f + j, 1f, 0f); p.r.setCellFiber(f + j, 1f, 0f) }
            }
            p.check("$label: тела")
            repeat(4) { step("$label: до удалений") }
            var merged = false
            var sprouted = 0
            val removeOrder = intArrayOf(0, 3, 7, 1, 4)
            for ((round, victim) in removeOrder.withIndex()) {
                for (k in ids.indices) if (k != victim && p.k.isBodyAlive(ids[k])) events(p, ids[k], counts[k], round * 5 + k, label, ::step)
                // Растущему — рождение клетки рядом с рождённой.
                val g = ids[6]
                if (p.k.isBodyAlive(g)) {
                    val first = p.k.bodyFirst(g)
                    for (k in grow.count / 2 until grow.count) {
                        val c = first + k
                        if (!p.k.isUnborn(c)) continue
                        var near = false
                        for (s in st.baked.vertStart[c] until st.baked.vertStart[c + 1]) {
                            val u = st.baked.vertOther[s]
                            if (!st.cellDead[u] && !st.cellUnborn[u]) { near = true; break }
                        }
                        if (near) { p.k.activate(c); p.r.activate(c); break }
                    }
                }
                repeat(2) { step("$label: раунд $round") }
                if (counts[victim] == 30) {
                    // Новое тело прямо перед уплотнением, без шага: столько же клеток, сколько в удаляемом пуле, —
                    // действующие множители совпали бы с миром по длине (ошибка 069c2f46), волокно короче описания.
                    val sprout = body(14f + round * 1.5f, 3f, 6, 5)
                    assertEquals("$label: растущее тело — с пул одиночек", counts[victim], sprout.count)
                    add(sprout, BooleanArray(sprout.count) { it < sprout.count / 2 })
                    sprouted++
                }
                val before = p.k.compactions
                p.k.removeBody(ids[victim]); p.r.removeBody(ids[victim])
                if (p.k.removedParticles > 0) { p.k.compact(); p.r.compact() }
                assertTrue("$label: уплотнение $round не случилось", p.k.compactions > before)
                assertEquals("$label: уплотнений", p.k.compactions, p.r.compactions)
                p.check("$label: уплотнение $round (удалено тело $victim)")
                if (victim == 3) {
                    // Последняя одиночка первого пула и первая второго — теперь в одном блоке.
                    val a = p.k.bodyFirst(ids[2]) + counts[2] - 1; val b = p.k.bodyFirst(ids[4])
                    assertEquals("$label: пулы одиночек подряд", a + 1, b)
                    merged = st.constraintBlocks!!.particleBlock[a] == st.constraintBlocks!!.particleBlock[b]
                }
                repeat(3) { step("$label: после уплотнения $round") }
            }
            assertTrue("$label: пулы одиночек вокруг удалённого тела не склеились", merged)
            assertEquals("$label: новое тело перед уплотнением", 1, sprouted)
            if (islands) assertTrue("$label: Kotlin не взял островов ($islandTicks тиков из $ticks) — сцена не про них",
                islandTicks > ticks / 2)
            // Запись снимка — каноническим путём (полная сборка) в обоих мирах: байты те же, дальше миры вровень.
            val kb = java.io.ByteArrayOutputStream().also { p.k.write(java.io.DataOutputStream(it)) }.toByteArray()
            assertArrayEquals("$label: снимки Kotlin и Rust различаются", kb, p.r.write(key))
            p.check("$label: после записи")
            repeat(5) { p.step("$label: после записи") }
        }
    }

    @Test fun transferMatchesSingleThread() = scene(RustScenes.STRICT, "один поток")

    @Test fun transferMatchesWithWorkers() = scene(RustScenes.withWorkers(4), "воркеров 4")

    /** Острова (ISLANDS=1, как RustIslandsParityTest): тень мира на воркер переживает уплотнение переносом. */
    @Test fun transferMatchesWithIslands() = scene(PhysicsConfig(mapOf("ISLANDS" to "1", "RB_WORKERS" to "3",
        "RB_PARALLEL_MIN" to "0")), "острова, воркеров 3", islands = true)

    /**
     * ПЕРЕНОС = ПОЛНАЯ СБОРКА У САМОГО RUST (как transferMatchesCanonicalCompaction в BlockTransferOracleTest): два
     * одинаковых мира Rust, первый уплотняется переносом (compact), второй — записью снимка (полная сборка производного).
     * Разделы отпечатка обязаны совпасть, кроме номера правки структуры (последнее в «counts») и версии касаний (в «misc»:
     * важно лишь, равна ли она структуре). Ловит то, что сверка с Kotlin не видит, если ошибка у обеих сторон одна:
     * поверхность на месте, перестройку касаний без строк контура (шаг 3д), пары покоя на месте.
     */
    @Test
    fun rustTransferMatchesCanonicalCompaction() {
        RustScenes.Pair(contacts = true).use { pa ->
            RustScenes.Pair(contacts = true).use { pb ->
                val a = pa.r; val b = pb.r
                val key = pa.k.materialKey()
                val defs = listOf(body(0f, 0f, 20, 14, bone = true), body(1.6f, 0f, 10, 8), body(2.9f, 0f, 12, 9, bone = true),
                    body(4.4f, 0f, 9, 7))
                val idsA = defs.map { a.addBody(it) }; val idsB = defs.map { b.addBody(it) }
                assertEquals("номера тел", idsA, idsB)
                // Мышцы клеток — без волокна, как у Kotlin: у погибших треугольников полная сборка оставляет в tri_fiber_by_id
                // прежние остатки, перенос — сдвинутые значения; решатель их не читает, а отпечаток разошёлся бы. Перенос
                // волокна сверяют сцены выше (Kotlin = Rust).
                for (w in listOf(a, b)) {
                    val f = w.bodyFirst(idsA[1])
                    for (j in 0 until 80 step 3) w.setCellScale(f + j, 0.8f)
                }
                fun ints(x: ByteArray) = java.nio.ByteBuffer.wrap(x).let { bb -> IntArray(x.size / 4) { bb.int }.toList() }
                // Свежи ли касания: версия касаний (misc, перед последним байтом) равна номеру правки структуры (counts).
                fun fresh(s: Map<String, ByteArray>): Boolean {
                    val m = s["misc"]!!
                    val cv = java.nio.ByteBuffer.wrap(m, m.size - 5, 4).int
                    return cv == ints(s["counts"]!!).last()
                }
                var checked = 0
                for (round in 0 until 3) {
                    for (w in listOf(a, b)) {
                        repeat(3) { w.step() }
                        val ec = w.edgeCount
                        var e = (round * 7919 + 13) % ec
                        for (guard in 0 until ec) { if (!w.isEdgeDead(e)) break; e = (e + 1) % ec }
                        if (!w.isEdgeDead(e)) w.killEdgeNow(e)
                        w.step()
                    }
                    a.removeBody(idsA[round]); if (a.removedParticles > 0) a.compact()
                    b.removeBody(idsB[round]); b.write(key)
                    val sa = RustDigest.sections(a.digest()); val sb = RustDigest.sections(b.digest())
                    assertEquals("круг $round: разделы отпечатка", sb.keys, sa.keys)
                    assertEquals("круг $round: счётчики мира", ints(sb["counts"]!!).dropLast(1), ints(sa["counts"]!!).dropLast(1))
                    val ma = sa["misc"]!!; val mb = sb["misc"]!!
                    assertTrue("круг $round: misc без версии касаний", ma.size == mb.size &&
                        ma.copyOfRange(0, ma.size - 5).contentEquals(mb.copyOfRange(0, mb.size - 5)) && ma.last() == mb.last())
                    assertEquals("круг $round: касания свежи относительно структуры", fresh(sb), fresh(sa))
                    val differ = sb.keys.filter { it != "counts" && it != "misc" && !sb[it]!!.contentEquals(sa[it]!!) }
                    assertEquals("круг $round: разделы, разошедшиеся после переноса и после полной сборки", emptyList<String>(), differ)
                    checked++
                    repeat(2) { a.step(); b.step() }
                }
                assertEquals("уплотнений сверено", 3, checked)
            }
        }
    }

    /**
     * Новое тело и уплотнение без шага между ними, волокно включено, уплотнений до того не было: массивы волокна короче
     * описания с новым телом (новое тело их не растит, растит шаг мышц), — уплотнение растит их по прежнему описанию
     * (ensureFiberSize Kotlin; у Rust описание в этот момент уже вынуто — длины передаются явно). В сцене выше после
     * первого уплотнения волокно длиннее описания (уплотнение его не укорачивает), и эта ветка там не видна.
     */
    @Test
    fun fiberArraysGrowBeforeCompaction() {
        RustScenes.Pair(contacts = true).use { p ->
            val st = p.k.state
            fun add(d: BodyDefinition): Int {
                val a = p.k.addBody(d); val b = p.r.addBody(d)
                assertEquals("номер тела", a, b)
                return a
            }
            val a = add(body(0f, 0f, 10, 8))
            val b = add(body(1.2f, 0f, 8, 6, bone = true))
            val first = p.k.bodyFirst(a)
            for (j in 0 until 80 step 2) {
                p.k.setCellFiber(first + j, 1f, 0f); p.r.setCellFiber(first + j, 1f, 0f)
                p.k.setCellScale(first + j, 0.8f); p.r.setCellScale(first + j, 0.8f)
            }
            repeat(3) { p.step("волокно") }
            add(body(2.4f, 0f, 9, 7))
            assertEquals("уплотнений ещё не было", 0, p.k.compactions)
            assertTrue("волокно связей уже по описанию", st.conFiberC2.size < st.body.linkCount)
            assertTrue("волокно треугольников уже по описанию", st.triFiberById.size < st.body.triCount)
            p.k.removeBody(b); p.r.removeBody(b)
            if (p.k.removedParticles > 0) { p.k.compact(); p.r.compact() }
            assertEquals("уплотнение", 1, p.k.compactions)
            assertEquals("уплотнений", p.k.compactions, p.r.compactions)
            p.check("уплотнение сразу после нового тела")
            repeat(5) { p.step("после уплотнения") }
        }
    }
}
