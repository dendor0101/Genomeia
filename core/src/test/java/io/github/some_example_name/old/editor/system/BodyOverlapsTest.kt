package io.github.some_example_name.old.editor.system

import io.github.some_example_name.old.editor.system.command.BodyRelinker
import io.github.some_example_name.old.editor.undo_redo_commands.EditorHarness
import io.github.some_example_name.old.editor.undo_redo_commands.UndoRedoCommand
import io.github.some_example_name.old.editor.undo_redo_commands.baseGenome
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Пересчёт связей после правки (EditorBodyRelinker, решение автора 09.12): связи дописываются только СДВИНУТЫМ правкой
 * клеткам, в деление позже рождённой из пары; несдвинутые перекрытия без связи (суставы встроенных геномов) не
 * трогаются; дописанное — часть той же правки, одна отмена откатывает всё.
 */
class BodyOverlapsTest {

    private fun layout(vararg cells: FloatArray) = BodyLayout(
        ids = IntArray(cells.size) { cells[it][0].toInt() },
        x = FloatArray(cells.size) { cells[it][1] },
        y = FloatArray(cells.size) { cells[it][2] },
        r = FloatArray(cells.size) { 0.5f },
        birth = IntArray(cells.size) { cells[it][3].toInt() }
    )

    /** id, x, y, тик рождения. */
    private fun c(id: Int, x: Float, y: Float, birth: Int) = floatArrayOf(id.toFloat(), x, y, birth.toFloat())

    @Test
    fun `сдвинутая клетка и новая — сдвинуты, остальные — нет`() {
        val before = layout(c(0, 0f, 0f, 0), c(1, 0.6f, 0f, 1), c(2, 5f, 0f, 1))
        val after = layout(c(0, 0f, 0f, 0), c(1, 0.6f, 0.3f, 1), c(2, 5f, 0f, 1), c(3, 9f, 9f, 2))
        assertEquals(listOf(false, true, false, true), BodyOverlaps.moved(before, after).toList())
    }

    @Test
    fun `связь — только у сдвинутых, в деление позже рождённой`() {
        // 0 — зигота; 1 рождена на тике 1 (связь с 0 есть); 2 — сдвинута правкой, рождена раньше 3;
        // 4 и 5 перекрываются без связи, но правка их не трогала — как сустав встроенного генома.
        val after = layout(
            c(0, 0f, 0f, 0), c(1, 0.6f, 0f, 1), c(2, 0.3f, 0.52f, 1), c(3, 0.9f, 0.52f, 3),
            c(4, 10f, 0f, 2), c(5, 10.6f, 0f, 2)
        )
        val moved = booleanArrayOf(false, false, true, false, false, false)
        val lists = mapOf(1 to setOf(0), 2 to emptySet(), 3 to emptySet(), 4 to emptySet(), 5 to emptySet<Int>())
        val links = BodyOverlaps.missingLinks(after, moved, lists)
        // 2 с 0 и 1: 2 родилась позже 0 и одновременно с 1 (тогда — в большую по номеру, 2); 3 с 2: 3 позже — пишется в 3.
        assertEquals(setOf(0, 1), links.getValue(2).keys)
        assertEquals(setOf(2), links.getValue(3).keys)
        assertTrue(4 !in links && 5 !in links, "несдвинутые перекрытия не трогаются")
        assertEquals(0.6f, links.getValue(3).getValue(2), 1e-4f)
    }

    /**
     * Запись 79d2fb086fce: 12 перечисляет 25, но 25 рождается позже — к рождению 12 её нет, связь в мире не появится.
     * Пара считается без связи, связь пишется в 25.
     */
    @Test
    fun `ранняя клетка перечисляет позднюю — связи нет, пишется в позднюю`() {
        val after = layout(c(12, 0f, 0f, 6), c(25, 0.6f, 0f, 7))
        val links = BodyOverlaps.missingLinks(after, booleanArrayOf(false, true), mapOf(12 to setOf(25), 25 to emptySet()))
        assertEquals(setOf(12), links.getValue(25).keys)
        assertTrue(!BodyOverlaps.linked(12, 6, 25, 7, mapOf(12 to setOf(25), 25 to emptySet())))
        assertTrue(BodyOverlaps.linked(12, 6, 25, 7, mapOf(12 to emptySet(), 25 to setOf(12))))
        assertTrue(BodyOverlaps.linked(12, 7, 25, 7, mapOf(12 to setOf(25), 25 to emptySet())), "один тик — хватит любой")
    }

    @Test
    fun `дописанные связи — часть той же правки, одна отмена откатывает всё`() {
        val harness = EditorHarness(baseGenome())
        val initial = harness.snapshot()
        val relinks = mapOf(5 to mapOf(1 to 0.55f))
        harness.stack.relinker = object : BodyRelinker {
            override fun snapshot() = BodyLayout(IntArray(0), FloatArray(0), FloatArray(0), FloatArray(0), IntArray(0))
            override fun stages(): List<GenomeStage> = harness.stages
            // Дописывает один раз: потом пара уже связана, как у настоящего пересчёта.
            var calls = 0
            override fun missingLinks(before: BodyLayout) = if (calls++ == 0) relinks else emptyMap()
        }
        // Правка, которая сама ничего не меняет в делении 5, — связь добавит пересчёт.
        harness.execute(object : UndoRedoCommand(harness.stages) {
            override fun execute(stages: List<GenomeStage>) = stages.toList()
        })
        val divide5 = harness.stages.flatMap { it.cellActions.values }.mapNotNull { it.divide }.single { it.id == 5 }
        assertTrue(divide5.physicalLink.containsKey(1), "связь 5–1 дописана")
        harness.undo()
        assertEquals(initial, harness.stages)
        harness.redo()
        assertTrue(harness.stages.flatMap { it.cellActions.values }.mapNotNull { it.divide }.single { it.id == 5 }
            .physicalLink.containsKey(1), "повтор — с дописанной связью")
    }
}
