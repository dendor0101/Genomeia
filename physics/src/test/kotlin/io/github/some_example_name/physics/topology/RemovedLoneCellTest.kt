package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * УДАЛЁННОЕ ТЕЛО ИЗ ОДНОЙ КЛЕТКИ НЕ ОСТАВЛЯЕТ УБИЙЦУ (отчёт игрока 61e470b2df3a, 07.12.2026: «зиготу съели, и всё, что
 * касается этого места, умирает»).
 *
 * removeBody замораживал клетки тела (обратная масса 0), но поверхность пересчитывал только у концов погашенных рёбер.
 * У одинокой клетки (зигота до первого деления) рёбер нет — она оставалась вершиной касаний, мёртвой и «неподвижной»:
 * центр любой клетки, подошедший к ней вплотную, давал заявку на гибель глубоким касанием, а сама точка не умирала.
 *
 * Здесь решётку гонят прямо через место удалённой одинокой клетки. Проверка проверяет своё: клетка до удаления в
 * касаниях, решётка действительно проходит через её место, а погибших в решётке нет.
 */
class RemovedLoneCellTest {
    private val link = RustScenes.LINK

    @Test
    fun removedLoneCellDoesNotKillPassers() {
        val w = PhysicsWorld(PhysicsConfig(mapOf("ISLANDS" to "0")), scale = RustScenes.SCALE)
        w.state.quiet = true
        w.state.contactsOn = true
        val h = link * kotlin.math.sqrt(3.0f) / 2f
        val pointX = 1f + 10f * link
        val pointY = 1f + h
        val lattice = w.addBody(RustScenes.lattice(4, 3, x0 = 1f, y0 = 1f))
        val lone = w.addBody(RustScenes.lattice(1, 1, x0 = pointX, y0 = pointY))
        val v = w.bodyFirst(lone)
        w.step()
        val ct = w.state.contacts!!
        assertTrue("одинокая клетка не в касаниях — сцена не та", ct.inContactSet(v))

        w.removeBody(lone)
        assertFalse("удалённая одинокая клетка осталась вершиной касаний", ct.inContactSet(v))

        val first = w.bodyFirst(lattice); val count = w.bodyCount(lattice)
        var passed = false
        for (t in 0 until 400) {
            for (k in 0 until count) w.setVelocity(first + k, 0.6f, 0f)
            w.step()
            for (k in 0 until count) if (w.state.px[first + k] > pointX + link) passed = true
            if (passed) break
        }
        assertTrue("решётка не дошла до места удалённой клетки", passed)
        var dead = 0
        for (k in 0 until count) if (w.state.cellDead[first + k]) dead++
        assertEquals("клетки решётки погибли на месте удалённой одинокой клетки", 0, dead)
    }
}
