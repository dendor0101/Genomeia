package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «В ОДИН ПОТОК» БЕЗ ПРОСМОТРА УЗКИХ ТЕЛ (computeSerialBlocks, 29.11.2026). Тело, чьи блоки лежат в пределах двух
 * соседних номеров, дальних соседей не имеет и не просматривается. Здесь флаги сборки сверяются с полным просмотром
 * соседей в двух связях от каждой частицы — тем, что считала проверка до сокращения. Мир: тела в один блок, в два, в
 * несколько (узкая решётка — соседи рядом по номеру) и широкая решётка 520×3, у которой сосед через два ряда — за два
 * блока (её прогон обязан выйти «в один поток»), плюс одиночки, делящие блок. Флаги сверяются и после дописывания тел
 * (computeSerialBlocksFrom), и после полной сборки.
 */
class SerialBlocksTest {
    private fun body(x0: Float, y0: Float, cols: Int, rows: Int): BodyDefinition = RustScenes.lattice(cols, rows, x0, y0)

    /** Полный просмотр: прогон «в один поток», если хоть у одной его частицы сосед в двух связях — дальше соседнего блока. */
    private fun reference(st: BodyState): BooleanArray {
        val layout = st.constraintBlocks!!
        val block = layout.particleBlock
        val start = st.baked.vertStart; val other = st.baked.vertOther
        val unsafe = BooleanArray(layout.bodyRuns)
        for (i in 0 until st.n) {
            val run = layout.bodyRunOf[block[i]]
            val bi = block[i]
            var far = false
            for (s in start[i] until start[i + 1]) {
                val j = other[s]
                if (kotlin.math.abs(block[j] - bi) > 1) far = true
                for (t in start[j] until start[j + 1]) if (kotlin.math.abs(block[other[t]] - bi) > 1) far = true
            }
            if (far) unsafe[run] = true
        }
        return BooleanArray(layout.blockCount) { unsafe[layout.bodyRunOf[it]] }
    }

    private fun assertFlags(st: BodyState, where: String): Int {
        val layout = st.constraintBlocks!!
        val want = reference(st)
        var serial = 0
        for (b in 0 until layout.blockCount) {
            assertEquals("$where: блок $b «в один поток»", want[b], layout.serialBlock[b])
            if (want[b]) serial++
        }
        assertEquals("$where: блоков в один поток", serial, layout.serialBlocks)
        return serial
    }

    @Test fun narrowShortcutMatchesFullScan() {
        val world = PhysicsWorld(PhysicsConfig(), scale = RustScenes.SCALE)
        val st = world.state
        st.quiet = true
        world.addBody(body(0f, 0f, 6, 5))                  // один блок
        world.addBody(body(0.5f, 0f, 30, 20))              // 600 частиц — два блока
        repeat(30) { world.addFree(2f + it * 0.05f, 2f, RustScenes.R) }   // одиночки делят блок
        world.addBody(body(0f, 1.5f, 40, 30))              // 1200 — три блока, соседи рядом по номеру
        world.addBody(body(0f, 3f, 520, 3))                // 1560 — сосед через два ряда за два блока
        world.addBody(body(3f, 0f, 8, 6))
        val serialAfterAppend = assertFlags(st, "после дописываний")
        assertTrue("широкая решётка обязана выйти «в один поток»", serialAfterAppend > 0)
        st.constraintBlocks = null
        st.initializeConstraintBlocks()
        val serialAfterBuild = assertFlags(st, "после полной сборки")
        assertEquals("дописывание и полная сборка — одни флаги", serialAfterAppend, serialAfterBuild)
        repeat(3) { world.step() }
    }
}
