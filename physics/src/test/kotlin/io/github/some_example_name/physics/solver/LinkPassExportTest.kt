package io.github.some_example_name.physics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ПОРЯДОК КАРТЫ ДАЁТ ТЕ ЖЕ БИТЫ (26.11.2026, LinkPassExport.kt, docs/CUDA_PORT.md).
 *
 * Ядро связей на GPU решает связи блока не по одной, а группами — уровнями зависимостей. Здесь тот же порядок проверяется
 * на процессоре: проход по группам (linkPassByGroups, внутри группы — задом наперёд) и тот же порядок циклом решателя
 * (linkPassInOrder) против обычного прохода блока (linkPassCpu), вперёд и назад, побитово. Мир — два квадрата из треугольников (крупный — на два блока решателя) после
 * нескольких тиков; вариант ядра — обычный (без мышц) и «клетки» с волокнами (как в игре: мышцы сжаты и расслаблены).
 * Проверка не пустая: связи двигают частицы, групп заметно меньше, чем связей.
 */
class LinkPassExportTest {
    private fun square(width: Int, shiftX: Float, shiftY: Float): BodyDefinition {
        val n = width * width
        val triangles = ArrayList<IntArray>(); val edges = linkedSetOf<Pair<Int, Int>>()
        fun tri(a: Int, b: Int, c: Int) {
            triangles.add(intArrayOf(a, b, c))
            for ((i, j) in arrayOf(a to b, b to c, c to a)) edges.add(minOf(i, j) to maxOf(i, j))
        }
        for (r in 0 until width - 1) for (c in 0 until width - 1) {
            val a = r * width + c; tri(a, a + 1, a + width); tri(a + 1, a + width + 1, a + width)
        }
        return BodyDefinition(FloatArray(n) { (it % width) + shiftX }, FloatArray(n) { (it / width) + shiftY },
            FloatArray(n) { 0.5f }, BooleanArray(n), BooleanArray(n),
            edges.map { it.first }.toIntArray(), edges.map { it.second }.toIntArray(),
            triangles.map { it[0] }.toIntArray(), triangles.map { it[1] }.toIntArray(), triangles.map { it[2] }.toIntArray(),
            FloatArray(triangles.size) { 1f }, emptyArray(), emptyArray(), 1f)
    }

    private fun world(muscles: Boolean, colors: Boolean): PhysicsWorld {
        // Порядок по цветам — закон (ColorOrder.kt); прежний порядок по номерам — COLOR_ORDER=0.
        val world = PhysicsWorld(PhysicsConfig(if (colors) emptyMap() else mapOf("COLOR_ORDER" to "0")))
        world.state.quiet = true
        world.sleepOn = false
        world.load(square(26, 0f, 0f).concat(square(9, 60f, 0f)))
        world.reset()
        if (muscles) {
            val st = world.state
            for (i in 0 until st.n) {
                if (i % 3 == 0) world.setCellScale(i, 0.7f) else if (i % 7 == 0) world.setCellScale(i, 1.3f)
                if (i % 2 == 0) world.setCellFiber(i, 0.8f, 0.6f)
            }
        }
        repeat(6) { world.step() }
        return world
    }

    private fun check(muscles: Boolean, kind: Int, colors: Boolean) {
        val world = world(muscles, colors)
        val st = world.state
        val h = DT / SUBSTEPS
        val e = st.exportLinkPass(h)
        assertEquals("вариант ядра", kind, e.kind)
        assertTrue("блоков решателя меньше двух — проверка не трогает границу блоков", e.blockCount >= 2)
        assertTrue("групп не меньше связей — порядок карты ничего не группирует", e.groupCount * 2 < e.linkOf.size)
        // По цветам выгрузка идёт порядком решателя: шагов на блок — столько, сколько цветов (у решётки — меньше 16).
        if (colors) for (b in 0 until e.blockCount) {
            val steps = e.blockGroup[b + 1] - e.blockGroup[b]
            assertTrue("блок $b: шагов $steps — выгрузка не по цветам решателя", steps <= 16)
        }
        val n = st.n
        // Встряска: без неё квадрат без мышц лежит в покое, и проход связей ничего не двигает.
        val x0 = FloatArray(n) { st.px[it] + ((it * 37) % 11 - 5) * 0.02f }
        val y0 = FloatArray(n) { st.py[it] + ((it * 53) % 13 - 6) * 0.02f }
        for (back in booleanArrayOf(false, true)) {
            // Положения — в те же массивы мира, а не новые: на них могут ссылаться другие части решателя.
            x0.copyInto(st.px); y0.copyInto(st.py)
            st.sweepBackwards = back
            st.linkPassCpu(h)
            val ax = st.px.copyOf(n); val ay = st.py.copyOf(n)
            x0.copyInto(st.px); y0.copyInto(st.py)
            st.linkPassByGroups(e, back)
            val bx = st.px.copyOf(n); val by = st.py.copyOf(n)
            // Тот же порядок циклом решателя (linkPassInOrder: им мерится цена другого порядка на процессоре).
            x0.copyInto(st.px); y0.copyInto(st.py)
            st.linkPassInOrder(e, back)
            val cx = st.px.copyOf(n); val cy = st.py.copyOf(n)
            var moved = 0
            for (i in 0 until n) if (ax[i] != x0[i] || ay[i] != y0[i]) moved++
            assertTrue("проход связей никого не сдвинул — проверка пустая", moved > n / 10)
            // Сырые биты: assertArrayEquals с допуском 0 не отличает −0 от +0.
            assertArrayEquals("x, ${if (back) "назад" else "вперёд"}", bits(ax), bits(bx))
            assertArrayEquals("y, ${if (back) "назад" else "вперёд"}", bits(ay), bits(by))
            assertArrayEquals("x циклом решателя, ${if (back) "назад" else "вперёд"}", bits(ax), bits(cx))
            assertArrayEquals("y циклом решателя, ${if (back) "назад" else "вперёд"}", bits(ay), bits(cy))
        }
    }

    private fun bits(a: FloatArray) = IntArray(a.size) { a[it].toRawBits() }

    @Test fun groupsGiveTheSameBitsAsTheBlockOrderPlainLinks() = check(muscles = false, kind = LinkPassExport.KIND_PLAIN, colors = true)

    @Test fun groupsGiveTheSameBitsAsTheBlockOrderMuscleCellsWithFibers() = check(muscles = true, kind = LinkPassExport.KIND_CELLS, colors = true)

    @Test fun levelsGiveTheSameBitsAsTheIdOrderPlainLinks() = check(muscles = false, kind = LinkPassExport.KIND_PLAIN, colors = false)

    @Test fun levelsGiveTheSameBitsAsTheIdOrderMuscleCellsWithFibers() = check(muscles = true, kind = LinkPassExport.KIND_CELLS, colors = false)
}
