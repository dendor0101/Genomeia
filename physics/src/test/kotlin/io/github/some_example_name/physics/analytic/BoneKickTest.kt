package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * ОТДАЧА КОСТИ В ПРЕДЕЛЕ ДЛИНЫ И ПРОЕКЦИЯ КОСТИ ПО МАССАМ (закон с 01.12.2026, находка 44, варианты А и Г).
 *
 * Ответ выписан из определения, а не взят у решателя: внутренняя стадия не меняет ни импульса Σ m·Δx, ни момента
 * Σ m·(x × Δx) тела, а кость двигается только как твёрдое тело. До 01.12 предел у связи «кость — мягкая клетка»
 * двигал одну мягкую клетку, и Σ m·Δx стадии был равен импульсу её поправки — его и ловят эти тесты.
 */
class BoneKickTest {

    /** Лоскут 4×2: левые два столбца — кость (4 клетки), правые — мягкая ткань. Массы клеток кости разные. */
    private fun boneWorld(): Pair<PhysicsWorld, Int> {
        val w = gameWorld().vacuum()
        val first = w.bodyFirst(w.addBody(patch(4, 2, bone = { c, _ -> c <= 1 })))
        val st = w.state
        // Массы кости 1, 2, 0.5, 4 (в единицах массы клетки): центр масс и средний центр клеток расходятся.
        val masses = floatArrayOf(1.0f, 2.0f, 0.5f, 4.0f)
        var k = 0
        for (i in first until first + 8) if (w.isBone(i)) { w.setMass(i, masses[k++]) }
        assertEquals("в кости четыре клетки", 4, k)
        return w to first
    }

    private class Snapshot(st: BodyState) { val x = st.px.copyOf(); val y = st.py.copyOf() }

    /** Импульс Σ m·Δx и момент Σ m·(x × Δx) стадии по всем подвижным частицам — от [before] до нынешних положений. */
    private fun BodyState.stageMomentum(before: Snapshot): FloatArray {
        var px = 0.0; var py = 0.0; var l = 0.0; var scale = 0.0
        for (i in 0 until n) {
            if (invMass[i] <= 0.0f) continue
            val m = 1.0 / invMass[i]
            val dx = (this.px[i] - before.x[i]).toDouble(); val dy = (this.py[i] - before.y[i]).toDouble()
            px += m * dx; py += m * dy
            l += m * (before.x[i] * dy - before.y[i] * dx)
            scale += m * sqrt(dx * dx + dy * dy)
        }
        return floatArrayOf(px.toFloat(), py.toFloat(), l.toFloat(), scale.toFloat())
    }

    private fun boneDistances(w: PhysicsWorld, first: Int): List<Float> {
        val bone = (first until first + 8).filter { w.isBone(it) }
        return bone.flatMap { a -> bone.filter { it > a }.map { b -> w.distance(a, b) } }
    }

    @Test fun `отдача предела - кость получает импульс мягкой клетки целиком и остаётся твёрдой`() {
        for (kernel in LIMIT_KERNELS) {
            val (w, first) = boneWorld()
            val st = w.state
            val boneCell = first + 1; val soft = first + 2
            assertTrue(w.isBone(boneCell))
            // Мягкую клетку оттянули вбок и вверх: связь длиннее предела, и её направление не через центр кости —
            // отдача и сдвигает, и поворачивает кость.
            st.px[soft] += 0.2f * T_LINK; st.py[soft] += 0.15f * T_LINK
            val distances = boneDistances(w, first)
            val before = Snapshot(st)
            kernel.run(st, DT / SUBSTEPS)
            // Сама стадия предела кость не двигает: отдача только копится.
            assertEquals("$kernel: до приложения кость на месте", before.x[boneCell], st.px[boneCell], 0.0f)
            val pending = st.stageMomentum(before)
            assertTrue("$kernel: предел без отдачи меняет импульс тела", abs(pending[0]) + abs(pending[1]) > 1e-3f * pending[3])
            st.applyBoneKicks()
            val m = st.stageMomentum(before)
            // Без отдачи импульс стадии — импульс поправки мягкой клетки, ~6e-3; допуск — шум float при положениях ~1.
            assertEquals("$kernel: импульс по x", 0.0f, m[0], 1e-5f)
            assertEquals("$kernel: импульс по y", 0.0f, m[1], 1e-5f)
            assertEquals("$kernel: момент", 0.0f, m[2], 1e-5f)
            assertTrue("$kernel: кость сдвинулась", st.px[boneCell] != before.x[boneCell] || st.py[boneCell] != before.y[boneCell])
            val after = boneDistances(w, first)
            // Положения порядка 1, у float шаг 1.2e-7: допуск — несколько шагов. Сдвиг одной клетки кости на отдачу
            // целиком (без жёсткости) менял бы расстояния на ~1e-3.
            for (k in distances.indices) assertEquals("$kernel: кость твёрдая", distances[k], after[k], 1e-6f)
            // Накопители погашены, список пуст.
            for (i in 0 until st.n) { assertEquals(0.0f, st.boneKickX[i], 0.0f); assertEquals(0.0f, st.boneKickY[i], 0.0f) }
            assertEquals(0, st.boneKickSink.count)
        }
    }

    @Test fun `проекция кости держит центр масс, а не средний центр клеток`() {
        val (w, first) = boneWorld()
        val st = w.state
        val bone = (first until first + 8).filter { w.isBone(it) }
        // Смять кость: одну клетку оттянуть.
        st.px[bone[1]] += 0.1f * T_LINK; st.py[bone[1]] -= 0.07f * T_LINK
        val before = Snapshot(st)
        for (b in st.rigidBones.indices) st.projectBone(b)
        val m = st.stageMomentum(before)
        // С весом 1 на клетку центр масс уезжал на ~1e-3 (массы 1, 2, 0.5, 4); допуск — шум float при положениях ~1.
        assertTrue("проекция что-то сдвинула", m[3] > 1e-3f)
        assertEquals("центр масс по x", 0.0f, m[0], 1e-5f)
        assertEquals("центр масс по y", 0.0f, m[1], 1e-5f)
    }
}
