package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * ДОПИСЫВАНИЕ БЛОКОВ В RUST (задача «без пересборок мира», 28.11.2026): сцена BlockAppendOracleTest — растущее тело,
 * гибель клеток, разрывы, рождения, тела разного размера (один блок, несколько блоков со своим набором швов, с костью)
 * и свободные частицы — на паре миров Kotlin и Rust. Каждый тик — сверка отпечатков; после каждого дописывания Rust
 * сравнивает свою раскладку по месту с полной сборкой на том же состоянии (RustWorld.blocksMatchFullBuild). Kotlin
 * сверяет то же своё в BlockAppendOracleTest — вместе это «Rust по месту = Kotlin по месту = полная сборка».
 */
class RustBlockAppendParityTest {
    @Before
    fun needLibrary() {
        assumeTrue("нет библиотеки физики Rust: ${RustPhysics.loadError}", RustPhysics.available)
    }

    private fun body(x0: Float, y0: Float, cols: Int, rows: Int, bone: Boolean = false): BodyDefinition =
        RustScenes.lattice(cols, rows, x0, y0, bones = if (bone) listOf(IntArray(cols) { it + cols }) else emptyList())

    private fun scene(p: RustScenes.Pair) {
        val st = p.k.state
        val grow = body(0f, 0f, 24, 22)
        val born = BooleanArray(grow.count) { it < grow.count / 2 }
        val growId = p.k.addBody(grow, born); p.r.addBody(grow, born)
        val boned = body(1.2f, 0f, 8, 6, bone = true)
        p.k.addBody(boned); p.r.addBody(boned)
        p.check("начало")
        var incremental = 0
        var deadRounds = 0
        for (round in 0 until 14) {
            repeat(2) { p.step("круг $round") }
            // Гибель клетки и разрыв — правят наборы по ходу тика (края контура, изгибы, пределы — в хвост).
            val first = p.k.bodyFirst(growId)
            val cell = first + (round * 37) % (grow.count / 2)
            if (!st.cellDead[cell]) { p.k.kill(cell); p.r.kill(cell) }
            val ec = st.baked.edgeCount
            var e = (round * 7919) % ec
            for (guard in 0 until ec) { if (!st.baked.edgeDead[e]) break; e = (e + 1) % ec }
            if (!st.baked.edgeDead[e]) { p.k.killEdge(e); p.r.killEdgeNow(e) }
            p.step("круг $round, разрыв")
            // Рождение: нерождённая клетка рядом с рождённой.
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
            p.step("круг $round, рождение")
            // Через круг — разрыв прямо перед новым телом (сцена BlockAppendOracleTest с нового закона, Kotlin 91491437):
            // в списках погибшие этого тика. Контур — до нового тела, как у killCell: иначе его обновит рождение
            // свободной частицы уже после дописывания, и края допишутся в хвост наборов (с полной сборкой не сверить).
            if (round % 2 == 1) {
                val ec2 = st.baked.edgeCount
                var e2 = (round * 104729) % ec2
                for (guard in 0 until ec2) { if (!st.baked.edgeDead[e2]) break; e2 = (e2 + 1) % ec2 }
                if (!st.baked.edgeDead[e2]) { p.k.killEdge(e2); p.r.killEdgeNow(e2) }
                st.refreshSurface(); p.r.refreshSurface()
            }
            // С погибшими в списках до нового закона дописывание шло полной сборкой; теперь дописывается всегда.
            val withDead = st.tearQueueN > 0 || st.baked.trianglesGone > 0
            val cols = if (round % 3 == 0) 30 else 6 + round
            val rows = if (round % 3 == 0) 20 else 5
            val def = body(2.5f + round * 0.9f, 1.5f, cols, rows, bone = round % 2 == 1)
            p.k.addBody(def); p.r.addBody(def)
            if (withDead) deadRounds++ else incremental++
            p.check("круг $round, тело")
            assertTrue("круг $round: раскладка Rust по месту ≠ полной сборке (подробности — в stderr)", p.r.blocksMatchFullBuild())
            // Свободные частицы: пул растёт телом-пулом из одиночек — они продолжают последний блок одиночек.
            repeat(40) { val x = 3f + round * 0.9f + it * 0.05f; p.k.addFree(x, 3f, RustScenes.R); p.r.addFree(x, 3f, RustScenes.R) }
            p.check("круг $round, свободные")
            assertTrue("круг $round, свободные: раскладка Rust по месту ≠ полной сборке", p.r.blocksMatchFullBuild())
        }
        assertTrue("дописывание без погибших в списках не пройдено ни разу ($incremental)", incremental >= 1)
        assertTrue("дописывание при погибших в списках не пройдено ни разу ($deadRounds)", deadRounds >= 1)
        // После дописываний мир живёт дальше: разрывы, гибель и упаковка на раскладке по месту.
        for (t in 0 until 30) {
            if (t % 5 == 0) {
                val ec = st.baked.edgeCount
                var e = (t * 104729) % ec
                for (guard in 0 until ec) { if (!st.baked.edgeDead[e]) break; e = (e + 1) % ec }
                if (!st.baked.edgeDead[e]) { p.k.killEdge(e); p.r.killEdgeNow(e) }
            }
            p.step("после дописываний")
        }
    }

    @Test
    fun appendedBlocksMatchKotlinAndFullBuild() {
        RustScenes.Pair(contacts = true).use { scene(it) }
    }

    /** То же с воркерами Rust: швы сдвигаются, черновики воркеров собираются заново, параллельный обход новых блоков. */
    @Test
    fun appendedBlocksWithWorkersMatch() {
        RustScenes.Pair(RustScenes.withWorkers(4), contacts = true).use { scene(it) }
    }

    /**
     * «В ОДИН ПОТОК» БЕЗ ПРОСМОТРА УЗКИХ ТЕЛ (Kotlin c149460a, сцена `SerialBlocksTest` основной сессии): тела в один
     * блок, в два, в несколько (соседи рядом по номеру), широкая решётка 520×3 (сосед через два ряда — за два блока, её
     * прогон обязан выйти «в один поток») и одиночки, делящие блок. Оракул Rust (blocksMatchFullBuild) сверяет флаги и
     * раскладки по месту, и полной сборки с полным просмотром соседей в двух связях от каждой частицы.
     */
    @Test
    fun serialFlagsMatchFullScan() {
        RustScenes.Pair(RustScenes.withWorkers(4), contacts = true).use { p ->
            fun add(def: BodyDefinition) { p.k.addBody(def); p.r.addBody(def) }
            add(body(0f, 0f, 6, 5))
            add(body(0.5f, 0f, 30, 20))
            repeat(30) { val x = 2f + it * 0.05f; p.k.addFree(x, 2f, RustScenes.R); p.r.addFree(x, 2f, RustScenes.R) }
            add(body(0f, 1.5f, 40, 30))
            add(body(0f, 3f, 520, 3))
            add(body(3f, 0f, 8, 6))
            p.check("после дописываний")
            assertTrue("широкая решётка обязана выйти «в один поток»", p.k.state.constraintBlocks!!.serialBlocks > 0)
            assertTrue("флаги Rust ≠ полному просмотру или раскладка ≠ полной сборке (подробности — в stderr)",
                p.r.blocksMatchFullBuild())
            repeat(3) { p.step("с воркерами") }
        }
    }

    /**
     * Первое тело мира без треугольников (верёвка — решётка в один ряд), потом тело с треугольниками (сцена
     * `BlockAppendOracleTest.trianglesAfterRopeFirstBody` основной сессии, 29.11.2026, коммит 6ea8be49). При сборке
     * наборы площадей пусты, а порядок по цветам включён: дописанному телу нужно место под раскраску площадей — без него
     * решатель падал на первом же тике (Kotlin — AIOOBE в coloredAreas, Rust — выход за границу в color_order).
     */
    @Test
    fun trianglesAfterRopeFirstBody() {
        RustScenes.Pair(contacts = true).use { p ->
            val st = p.k.state
            val rope = body(0f, 0f, 12, 1)
            p.k.addBody(rope); p.r.addBody(rope)
            assertTrue("у верёвки нет треугольников", st.triCount == 0)
            val cloth = body(0.6f, 0.2f, 6, 5)
            p.k.addBody(cloth); p.r.addBody(cloth)
            assertTrue("у второго тела есть треугольники", st.triCount > 0)
            assertTrue("порядок по цветам выключен — тест не проверяет своё", st.colorOrderOn)
            p.check("после тела с треугольниками")
            assertTrue("раскладка Rust по месту ≠ полной сборке", p.r.blocksMatchFullBuild())
            repeat(5) { p.step("после тела с треугольниками") }
            assertTrue("после шагов: раскладка Rust по месту ≠ полной сборке", p.r.blocksMatchFullBuild())
        }
    }
}
