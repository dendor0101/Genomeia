package io.github.some_example_name.physics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ДИАПАЗОНЫ БОДРСТВУЮЩИХ ЧАСТИЦ ПОСЛЕ НОВОГО ТЕЛА (BodySleep.append, 01.12.2026): новое тело дописывает свой диапазон к
 * собранным, а не помечает их на пересборку проходом по всем частицам мира. Здесь мир, где часть организмов спит;
 * диапазоны сразу после нового тела (без пересборки) обязаны совпасть с пересобранными с нуля. Если бы дописывания не было,
 * диапазоны остались бы без нового тела и тест упал бы. Проверяется и случай, когда последний прежний диапазон кончается
 * на начале нового тела (продолжение), и когда перед ним спящий (новый диапазон).
 */
class AwakeSpansAppendTest {
    private val link = RustScenes.LINK

    private fun spans(st: BodyState): List<Pair<Int, Int>> {
        val s = st.sleep
        return (0 until s.spanCount).map { s.spanStart[it] to s.spanEnd[it] }
    }

    private fun check(lastAsleep: Boolean) {
        val w = PhysicsWorld(PhysicsConfig(mapOf("ISLANDS" to "0")), scale = RustScenes.SCALE)
        w.state.quiet = true
        w.sleepOn = true
        // Спящий и бодрствующий: бодрствующего толкает мышца, спящий стоит. Последним в мире — тот, кто нужен случаю.
        val mover = RustScenes.lattice(8, 6, x0 = 1f, y0 = 1f, muscles = listOf(IntArray(8) { 16 + it }))
        val rest = RustScenes.lattice(6, 5, x0 = 1f + 20f * link, y0 = 1f)
        if (lastAsleep) { w.addBody(mover); w.addBody(rest) } else { w.addBody(rest); w.addBody(mover) }
        for (t in 0 until 200) {
            val v = if ((t / 12) % 2 == 0) 1f else 0f
            for (m in 0 until w.muscleCount) w.setMuscleTarget(m, v)
            w.step()
        }
        val st = w.state
        assertTrue("никто не уснул — сцена не про сон", st.sleep.asleepCount > 0)
        st.prepareAwakeSpans()
        val before = spans(st)
        w.addBody(RustScenes.lattice(5, 4, x0 = 1f + 40f * link, y0 = 1f))
        val appended = spans(st)
        st.sleep.forceScope(st.sleep.scope)
        st.prepareAwakeSpans()
        val rebuilt = spans(st)
        assertEquals("диапазоны после нового тела (последний прежний ${if (lastAsleep) "спит" else "бодрствует"}; до тела $before)",
            rebuilt, appended)
    }

    @Test fun appendAfterSleepingBody() = check(lastAsleep = true)

    @Test fun appendAfterAwakeBody() = check(lastAsleep = false)
}
