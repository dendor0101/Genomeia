package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Шов двух мышц в противофазе (закон с 07.12.2026, MuscleDriver.isSeam): команды по разные стороны от 1. У клетки на
 * шве побеждает сжатие, связь и треугольник шва держат 1, волокна у них нет. Без шва выбор прежний побитово.
 */
class MuscleSeamTest {
    /** Прежнее правило (до 07.12): сильнее — дальше от 1, при равном удалении — меньший. */
    private fun oldStronger(a: Float, b: Float): Float {
        val da = abs(a - 1f); val db = abs(b - 1f)
        return if (da > db || (da == db && a <= b)) a else b
    }
    private fun oldWeaker(a: Float, b: Float): Float = if (oldStronger(a, b) == a && a != b) b else a

    /** Сжатия, 1 рядом и сама 1, расслабления; 0.6 и 1.4 во float одинаково далеко от 1 — ничья прежнего правила. */
    private val values = floatArrayOf(0.25f, 0.5f, Math.nextDown(0.6f), 0.6f, 0.75f, 0.9f, Math.nextDown(1f), 1f,
        Math.nextUp(1f), 1.1f, 1.25f, 1.4f, Math.nextUp(1.4f), 1.5f, 2f)

    private fun same(what: String, expected: Float, actual: Float) =
        assertEquals("$what: ждали $expected, вышло $actual", expected.toRawBits(), actual.toRawBits())

    @Test fun `без шва выбор прежний`() {
        var pairs = 0
        for (a in values) for (b in values) {
            if (isSeam(a, b)) continue
            pairs++
            same("сильнейшая из $a и $b", oldStronger(a, b), strongerScale(a, b))
            same("слабейшая из $a и $b", oldWeaker(a, b), weakerScale(a, b))
        }
        assertTrue("пар без шва $pairs", pairs > 100)
    }

    @Test fun `на шве побеждает сжатие, связь держит 1`() {
        var seams = 0
        for (a in values) for (b in values) {
            if (!isSeam(a, b)) continue
            seams++
            same("сильнейшая из $a и $b", minOf(a, b), strongerScale(a, b))
            same("слабейшая из $a и $b", 1f, weakerScale(a, b))
        }
        assertTrue("пар со швом $seams", seams > 50)
        // Ничья прежнего правила: 0.6 и 1.4 одинаково далеко от 1, и победитель сменялся от округления.
        assertTrue("0.6 и 1.4 во float — ничья", abs(0.6f - 1f) == abs(1.4f - 1f))
        same("сильнейшая из 0.6 и 1.4", 0.6f, strongerScale(0.6f, 1.4f))
        same("сильнейшая из 0.6 и 1.4 + ulp", 0.6f, strongerScale(0.6f, Math.nextUp(1.4f)))
    }

    /** Сильнейшая в кольце клетки и множитель треугольника — от порядка соседей и вершин не зависят. */
    @Test fun `выбор не зависит от порядка`() {
        for (a in values) for (b in values) for (c in values) {
            val orders = listOf(floatArrayOf(a, b, c), floatArrayOf(a, c, b), floatArrayOf(b, a, c),
                floatArrayOf(b, c, a), floatArrayOf(c, a, b), floatArrayOf(c, b, a))
            val ring = orders.map { strongerScale(strongerScale(it[0], it[1]), it[2]).toRawBits() }.toSet()
            assertEquals("сильнейшая из $a, $b, $c", 1, ring.size)
            val tri = orders.map { weakerScale(weakerScale(it[0], it[1]), it[2]).toRawBits() }.toSet()
            assertEquals("треугольник $a, $b, $c", 1, tri.size)
            if (isSeam(a, b) || isSeam(a, c) || isSeam(b, c)) same("треугольник со швом $a, $b, $c", 1f, Float.fromBits(tri.first()))
        }
    }

    @Test fun `волокно на шве не выбирается`() {
        assertEquals("шов", -1, drivingEndAt(0, 1, floatArrayOf(0.6f, 1.4f)))
        assertEquals("шов наоборот", -1, drivingEndAt(0, 1, floatArrayOf(1.4f, 0.6f)))
        assertEquals("два сжатия — ведёт слабейшее", 1, drivingEndAt(0, 1, floatArrayOf(0.6f, 0.8f)))
        assertEquals("сжатие и ткань — ведёт ткань", 1, drivingEndAt(0, 1, floatArrayOf(0.6f, 1f)))
    }

    /** Масштаб мира игры, как в FiberTest: связь 0.0288, радиус 0.024 единицы физики. */
    private val link = 0.0288f
    private val r = 0.024f
    private val cols = 8
    private val rows = 4

    private fun world() = PhysicsWorld(PhysicsConfig(), workers = null,
        scale = WorldScale(meanLinkLength = link, meanCellArea = r * r)).apply { state.quiet = true }

    /** Решётка cols × rows: связи по x, по y и диагональ, по два треугольника на ячейку. */
    private fun grid(): BodyDefinition {
        val n = cols * rows
        fun id(c: Int, row: Int) = row * cols + c
        val la = ArrayList<Int>(); val lb = ArrayList<Int>()
        val ta = ArrayList<Int>(); val tb = ArrayList<Int>(); val tc = ArrayList<Int>(); val area = ArrayList<Float>()
        for (row in 0 until rows) for (c in 0 until cols) {
            if (c + 1 < cols) { la += id(c, row); lb += id(c + 1, row) }
            if (row + 1 < rows) { la += id(c, row); lb += id(c, row + 1) }
            if (c + 1 < cols && row + 1 < rows) {
                la += id(c, row); lb += id(c + 1, row + 1)
                ta += id(c, row); tb += id(c + 1, row); tc += id(c + 1, row + 1); area += link * link
                ta += id(c, row); tb += id(c + 1, row + 1); tc += id(c, row + 1); area += link * link
            }
        }
        return BodyDefinition(
            FloatArray(n) { 1.0f + (it % cols) * link }, FloatArray(n) { 1.0f + (it / cols) * link },
            FloatArray(n) { r }, BooleanArray(n), BooleanArray(n),
            la.toIntArray(), lb.toIntArray(), ta.toIntArray(), tb.toIntArray(), tc.toIntArray(), area.toFloatArray(),
            emptyArray(), emptyArray(), 1f,
        )
    }

    /** Левая половина решётки под командой [a], правая — [b]; итог — вид каждой связи: 1, «-» сжатие, «+» расслабление. */
    private fun linkKinds(a: Float, b: Float): String {
        val w = world()
        val first = w.bodyFirst(w.addBody(grid()))
        for (row in 0 until rows) for (c in 0 until cols) w.setCellScale(first + row * cols + c, if (c < cols / 2) a else b)
        repeat(120) { w.step() }
        assertEquals("кольца совпадают с полным пересчётом", 0, w.cellScaleMismatches())
        val st = w.state
        val kinds = StringBuilder()
        for (c in 0 until st.conCount) { val s = st.conCellScale[c]; kinds.append(if (s == 1f) '1' else if (s < 1f) '-' else '+') }
        return kinds.toString()
    }

    /**
     * Отчёты 29.11 и 07.12: в противофазе обе команды одинаково далеко от 1, и прежде победителя решало округление —
     * шов прыгал между «сожмись» и «длина 1, мягко». Теперь вид связей один при ничьей и при перевесе в один ulp.
     */
    @Test fun `шов не зависит от округления команд`() {
        val tie = linkKinds(0.6f, 1.4f)
        assertEquals("расслабление дальше от 1 на ulp", tie, linkKinds(0.6f, Math.nextUp(1.4f)))
        assertEquals("сжатие дальше от 1 на ulp", tie, linkKinds(Math.nextDown(0.6f), 1.4f))
        assertTrue("нет сжатых связей: $tie", '-' in tie)
        assertTrue("нет расслабленных связей: $tie", '+' in tie)
        assertTrue("нет связей шва: $tie", '1' in tie)
    }
}
