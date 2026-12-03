package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Button
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.ui.Window
import com.badlogic.gdx.scenes.scene2d.utils.Disableable
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.core.color_picker.ColorPicker
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.geometry.CellPlacement
import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.TutorialSteps
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import io.github.some_example_name.old.features.editor.dialog.ActionDialog
import io.github.some_example_name.old.features.editor.dialog.ActionDialogType
import io.github.some_example_name.old.features.editor.dialog.MutateOrDivideDialog
import io.github.some_example_name.old.systems.genomics.genome.DEFAULT_GENOME_NAME

/** Что подсветить в этом кадре (TutorialHighlight рисует). */
sealed class GuideTarget {
    /** Кнопка, поле, список — рамка вокруг актёра. */
    class Box(val actor: Actor) : GuideTarget()

    /** Пункт [index] раскрытого списка [box]. */
    class ListItem(val box: SelectBox<*>, val index: Int) : GuideTarget()

    /** Клетка на поле: центр и радиус в координатах поля. */
    class Ring(val x: Float, val y: Float, val r: Float) : GuideTarget()

    /** Клетку тащить: кольцо и стрелка по направлению ([dx], [dy] — единичный). */
    class Drag(val x: Float, val y: Float, val r: Float, val dx: Float, val dy: Float) : GuideTarget()
}

/**
 * ПРОВОДНИК ОБУЧЕНИЯ: на каждом шаге — что нажать прямо сейчас (просьба автора 03.12.2026: «каждый дурак должен суметь
 * пройти гайд», даже не читая текст — глазами и нажатиями, как презентацию).
 *
 * Решение — по шагу и живому состоянию редактора: стадия, какие клетки на ней могут делиться и мутировать, где
 * полупрозрачные, что выбрано в открытом окне клетки (тип, формула, поля, цвет), открыт ли список, нажат ли Ctrl, какая
 * связь уже проведена. Подсвечивается только верхнее окно: под открытым выбором цвета окно клетки не подсвечивается.
 *
 * Только вид: читает состояние редактора и сцены, ничего не меняет — на геном, команды и повтор .bug не влияет. Цена —
 * обход клеток текущей стадии на кадр (десятки), место для деления ищется только при смене стадии или генома.
 */
class TutorialGuide(private val tutorial: EditorTutorial) {

    private val editor = DIGenomeEditorContainer

    fun target(stage: Stage): GuideTarget? {
        val top = topWindow(stage)
        if (tutorial.isStepDone) return button(stage, top, TutorialTargets.NEXT_STEP)
        val step = tutorial.step
        return when (step.id) {
            "timeline" -> button(stage, top, TutorialTargets.NEXT_STAGE)
            "first_divide" -> makeCell(stage, top, type = null)
            "divide_leaf" -> makeCell(stage, top, type = TutorialSteps.LEAF)
            "repeat" -> repeatLast(stage, top)
            "move" -> moveCell(stage, top)
            "undo" -> button(stage, top, if (tutorial.isDone(0)) TutorialTargets.REDO else TutorialTargets.UNDO)
            "mutate" -> if (!tutorial.isDone(0)) mutateLeaf(stage, top) else seeResult(stage, top)
            "color" -> if (!tutorial.isDone(0)) changeColor(stage, top) else seeResult(stage, top)
            "remove" -> when {
                !tutorial.isDone(0) -> removeBranch(stage, top)
                !tutorial.isDone(1) -> cancelMutation(stage, top)
                else -> button(stage, top, TutorialTargets.END)
            }
            "neural_links" -> chainLinks(stage, top)
            "link_color" -> colorLink(stage, top)
            "controller" -> when {
                !tutorial.isDone(0) -> makeCell(stage, top, TutorialSteps.CONTROLLER)
                !tutorial.isDone(1) -> makeCell(stage, top, TutorialSteps.TAIL)
                else -> linkTypes(stage, top, { it == TutorialSteps.CONTROLLER }, { it == TutorialSteps.TAIL })
            }
            "clock" -> when {
                !tutorial.isDone(0) -> makeCell(stage, top, TutorialSteps.NEURON, formula = TutorialSteps.TIME)
                !tutorial.isDone(2) -> makeCell(stage, top, TutorialSteps.NEURON, formula = TutorialSteps.COS, a = 5f, c = 1f)
                else -> linkCells(stage, top, findNeuron(TutorialSteps.TIME), findNeuron(TutorialSteps.COS))
            }
            "muscles" -> feedFromCos(stage, top, TutorialSteps.MUSCLE, need = 2)
            "chameleon" -> feedFromCos(stage, top, TutorialSteps.CHAMELEON, need = 1)
            "frankenstein" -> save(stage, top)
            else -> null
        }
    }

    // ------------------------------------------------------------ окна и кнопки

    /** Верхнее видимое окно сцены или null: подсвечивается только оно (или экран, если окон нет). */
    private fun topWindow(stage: Stage): Window? {
        val children = stage.root.children
        for (k in children.size - 1 downTo 0) {
            val a = children[k]
            if (a is Window && a.isVisible) return a
        }
        return null
    }

    /** Кнопка по имени — в верхнем окне, а без окон — на экране; видимая и доступная. */
    private fun button(stage: Stage, top: Window?, name: String): GuideTarget? {
        val actor = find(top ?: stage.root, name) ?: return null
        return GuideTarget.Box(actor)
    }

    private fun find(root: Group, name: String): Actor? {
        val actor = root.findActor<Actor>(name) ?: return null
        if (!visible(actor)) return null
        if (actor is Disableable && actor.isDisabled) return null
        return actor
    }

    private fun visible(actor: Actor): Boolean {
        var a: Actor? = actor
        while (a != null) {
            if (!a.isVisible) return false
            a = a.parent
        }
        return actor.stage != null
    }

    /** Переключатель (повтор, нейросвязи на телефоне), пока он выключен. */
    private fun toggleOff(stage: Stage, top: Window?, name: String): GuideTarget? {
        val actor = find(top ?: stage.root, name) as? Button ?: return null
        return if (actor.isChecked) null else GuideTarget.Box(actor)
    }

    /** Список с ключами пунктов (userObject): раскрыт — пункт [key], закрыт — сам список, если выбран не он. */
    private fun choose(stage: Stage, top: Window, name: String, key: String): GuideTarget? {
        val box = find(top, name) as? SelectBox<*> ?: return null
        @Suppress("UNCHECKED_CAST")
        val keys = box.userObject as? List<String> ?: return null
        val index = keys.indexOf(key)
        if (index < 0 || box.selectedIndex == index) return null
        if (box.scrollPane.stage != null) return GuideTarget.ListItem(box, index)
        return GuideTarget.Box(box)
    }

    // ------------------------------------------------------------ клетки стадии

    private class CellAt(val index: Int, val genomeId: Int, val type: String)

    /** Настоящие (не полупрозрачные) клетки текущей стадии по порядку номеров. */
    private fun cellsNow(): List<CellAt> {
        val out = ArrayList<CellAt>()
        val list = editor.cellList
        editor.cellReplay.forEachInTick(editor.currentTick) { cellType, index, genomeId, _, _, _ ->
            out += CellAt(index, genomeId, list[cellType.toInt()].key)
        }
        out.sortBy { it.index }
        return out
    }

    private fun stageActions() = editor.editorSimulationSystem.genomeStageInstruction.getOrNull(editor.currentTick)?.cellActions

    private fun ring(index: Int): GuideTarget {
        val p = editor.particleEntity
        return GuideTarget.Ring(p.x(index), p.y(index), p.radius[index])
    }

    /** Ключ кэша мест для деления: стадия и геном (история правок). */
    private var placeKey = Long.MIN_VALUE
    private val canPlace = HashMap<Int, Boolean>()

    /** У клетки есть место для дочери (самой мелкой) — как решает окно клетки (LeftRightClickManager). */
    private fun hasPlace(index: Int): Boolean {
        val history = editor.commandEditorStackManager
        val key = (editor.currentTick.toLong() shl 40) xor (editor.lastTick.toLong() shl 20) xor
            (history.undoStack.size.toLong() shl 10) xor history.redoStack.size.toLong()
        if (key != placeKey) { placeKey = key; canPlace.clear() }
        return canPlace.getOrPut(index) {
            editor.cellSearchManager.getPositionForNewCell(index, CellPlacement.CHILD_RADIUS_MIN, editor.symmetryManager) != null
        }
    }

    /** Клетки, которые на этой стадии ещё могут поделиться. */
    private fun dividers(): List<CellAt> {
        val actions = stageActions()
        return cellsNow().filter { c -> actions?.get(c.genomeId)?.divide == null && hasPlace(c.index) }
    }

    /** Клетки типа [type] (не полупрозрачные), которые на этой стадии ещё не мутируют. */
    private fun mutable(type: String?): List<CellAt> {
        val actions = stageActions()
        return cellsNow().filter { c -> (type == null || c.type == type) && actions?.get(c.genomeId)?.mutate == null && c.type != TutorialSteps.ZYGOTE }
    }

    // ------------------------------------------------------------ шаги

    /**
     * Сделать клетку делением: выбор «Разделить», в окне — тип [type] (null — любой), формула и поля нейрона, «Разделить».
     * Без окна — клетка, которая может поделиться; таких нет — на следующую стадию.
     */
    private fun makeCell(stage: Stage, top: Window?, type: String?, formula: String? = null, a: Float? = null, c: Float? = null): GuideTarget? {
        when (top) {
            is MutateOrDivideDialog -> return button(stage, top, TutorialTargets.DIVIDE)
            is ActionDialog -> {
                if (top.actionDialogType != ActionDialogType.DIVIDE) return null
                if (type != null) choose(stage, top, TutorialTargets.CELL_TYPE, type)?.let { return it }
                if (formula != null) choose(stage, top, TutorialTargets.FORMULA, formula)?.let { return it }
                val action = top.actionSystem.action
                if (a != null && action.a != a) find(top, TutorialTargets.FIELD_A)?.let { return GuideTarget.Box(it) }
                if (c != null && action.c != c) find(top, TutorialTargets.FIELD_C)?.let { return GuideTarget.Box(it) }
                return button(stage, top, TutorialTargets.DIVIDE)
            }
            null -> {}
            else -> return null
        }
        val cells = dividers()
        // Делит лучше лист или зигота: дочь рядом с ними точно видна.
        val pick = cells.firstOrNull { it.type == TutorialSteps.LEAF || it.type == TutorialSteps.ZYGOTE } ?: cells.firstOrNull()
        return pick?.let { ring(it.index) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /** Повтор последнего действия: на телефоне сначала кнопка повтора; клетка, которая может поделиться; нет — дальше. */
    private fun repeatLast(stage: Stage, top: Window?): GuideTarget? {
        if (top != null) return null
        if (PlatformTuning.isTouchUi) toggleOff(stage, null, TutorialTargets.REPEAT)?.let { return it }
        return dividers().firstOrNull()?.let { ring(it.index) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /**
     * Перемещение: двигать можно полупрозрачную клетку на её стадии. На последней стадии их нет — «<» на стадию назад;
     * на нужной — кольцо и стрелка «тяни» от родителя наружу.
     */
    private fun moveCell(stage: Stage, top: Window?): GuideTarget? {
        if (top != null) return null
        val ghost = ghostsNow().firstOrNull()
        if (ghost == null || editor.currentTick >= editor.lastTick) return button(stage, null, TutorialTargets.PREV_STAGE)
        val p = editor.particleEntity
        val parent = editor.cellEntity.parentIndex[ghost]
        var dx = 1f; var dy = 0f
        if (parent >= 0) {
            dx = p.x(ghost) - p.x(parent); dy = p.y(ghost) - p.y(parent)
            val len = kotlin.math.sqrt(dx * dx + dy * dy)
            if (len > 1e-4f) { dx /= len; dy /= len } else { dx = 1f; dy = 0f }
        }
        return GuideTarget.Drag(p.x(ghost), p.y(ghost), p.radius[ghost], dx, dy)
    }

    /** Полупрозрачные клетки текущей стадии (дочери её делений). */
    private fun ghostsNow(): List<Int> = ghostsAt(editor.currentTick)

    private fun ghostsAt(tick: Int): List<Int> {
        val actions = editor.editorSimulationSystem.genomeStageInstruction.getOrNull(tick)?.cellActions ?: return emptyList()
        val map = editor.editorSimulationSystem.mapCellGenomeIdToIndex
        return actions.values.mapNotNull { a -> a.divide?.id?.let { id -> map.get(id) }?.takeIf { i -> i >= 0 } }.sorted()
    }

    /** Мутация Leaf в Fat: выбор «Мутировать», в окне — тип Fat, «Мутировать»; без окна — лист, который ещё не мутирует. */
    private fun mutateLeaf(stage: Stage, top: Window?): GuideTarget? {
        when (top) {
            is MutateOrDivideDialog -> return button(stage, top, TutorialTargets.MUTATE)
            is ActionDialog -> {
                if (top.actionDialogType != ActionDialogType.MUTATION) return null
                choose(stage, top, TutorialTargets.CELL_TYPE, TutorialSteps.FAT)?.let { return it }
                return button(stage, top, TutorialTargets.MUTATE)
            }
            null -> {}
            else -> return null
        }
        // Правка видна на следующей стадии — на последней её не посмотреть: сначала на стадию назад.
        if (editor.currentTick >= editor.lastTick) return button(stage, null, TutorialTargets.PREV_STAGE)
        return mutable(TutorialSteps.LEAF).firstOrNull()?.let { ring(it.index) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /** Цвет: клетка → «Мутировать» → «Цвет клетки» → палитра → «Ok» → «Мутировать» (или «Разделить» / «Изменить»). */
    private fun changeColor(stage: Stage, top: Window?): GuideTarget? {
        when (top) {
            is ColorPicker -> {
                val name = if (top.pickedColor == top.colorInit) TutorialTargets.COLOR_PICKER else TutorialTargets.COLOR_OK
                return button(stage, top, name)
            }
            is MutateOrDivideDialog -> return button(stage, top, TutorialTargets.MUTATE)
            is ActionDialog -> {
                val action = top.actionSystem.action
                val original = top.clickedCell.actual?.color ?: top.actionSystem.getCellColor()
                if (action.color == null || action.color == original) return button(stage, top, TutorialTargets.CELL_COLOR)
                return button(stage, top, when (top.actionDialogType) {
                    ActionDialogType.DIVIDE -> TutorialTargets.DIVIDE
                    ActionDialogType.MUTATION -> TutorialTargets.MUTATE
                    ActionDialogType.CHANGE_REMOVE -> TutorialTargets.CHANGE
                })
            }
            null -> {}
            else -> return null
        }
        if (editor.currentTick >= editor.lastTick) return button(stage, null, TutorialTargets.PREV_STAGE)
        return mutable(null).firstOrNull()?.let { ring(it.index) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /** Правка сделана — на следующую стадию, посмотреть результат. */
    private fun seeResult(stage: Stage, top: Window?): GuideTarget? =
        if (top != null) null else button(stage, null, TutorialTargets.NEXT_STAGE)

    /**
     * Удалить ветку: назад до ближайшей стадии с полупрозрачными клетками (не дальше — удаление там снимает всю ветку),
     * кольцо на полупрозрачной, «Удалить».
     */
    private fun removeBranch(stage: Stage, top: Window?): GuideTarget? {
        when (top) {
            is ActionDialog -> return if (top.actionDialogType == ActionDialogType.CHANGE_REMOVE) button(stage, top, TutorialTargets.REMOVE) else null
            null -> {}
            else -> return null
        }
        val ghost = ghostsNow().lastOrNull()
        if (ghost != null && editor.currentTick < editor.lastTick) return ring(ghost)
        return if (editor.currentTick > 0) button(stage, null, TutorialTargets.PREV_STAGE) else null
    }

    /** Отменить мутацию: к ближайшей стадии, где клетка мутирует, кольцо на ней, «Мутировать» в выборе, «Отменить мутацию». */
    private fun cancelMutation(stage: Stage, top: Window?): GuideTarget? {
        when (top) {
            is MutateOrDivideDialog -> return button(stage, top, TutorialTargets.MUTATE)
            is ActionDialog -> return if (top.actionDialogType == ActionDialogType.MUTATION) button(stage, top, TutorialTargets.CANCEL_MUTATION) else null
            null -> {}
            else -> return null
        }
        val stages = editor.editorSimulationSystem.genomeStageInstruction
        fun mutatedAt(tick: Int): Int? {
            val actions = stages.getOrNull(tick)?.cellActions ?: return null
            val map = editor.editorSimulationSystem.mapCellGenomeIdToIndex
            return actions.entries.filter { it.value.mutate != null }.mapNotNull { map.get(it.key).takeIf { i -> i >= 0 } }.minOrNull()
        }
        val now = editor.currentTick
        mutatedAt(now)?.let { return ring(it) }
        for (t in now - 1 downTo 0) if (mutatedAt(t) != null) return button(stage, null, TutorialTargets.PREV_STAGE)
        for (t in now + 1 until stages.size) if (mutatedAt(t) != null) return button(stage, null, TutorialTargets.NEXT_STAGE)
        return null
    }

    // ------------------------------------------------------------ нейросвязи

    /** Пары клеток со связью на следующей стадии (как их рисует редактор), без направления. */
    private fun linkedPairs(): Set<Long> {
        val out = HashSet<Long>()
        editor.neuralLinkReplay.forEachInTick(editor.nextStageTick) { _, _, a, b ->
            out += pairKey(a, b)
        }
        return out
    }

    private fun pairKey(a: Int, b: Int): Long = (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()

    /**
     * Провести связь [from] → [to]. На телефоне — сначала кнопка «Нейро-связи», на ПК подсказка появляется, пока зажат
     * Ctrl: кольцо на источнике, после касания источника — на приёмнике. Клеток нет на этой стадии — в конец.
     */
    private fun linkCells(stage: Stage, top: Window?, from: Int?, to: Int?): GuideTarget? {
        if (top != null) return null
        if (from == null || to == null) {
            return if (editor.currentTick < editor.lastTick) button(stage, null, TutorialTargets.END) else null
        }
        if (PlatformTuning.isTouchUi) toggleOff(stage, null, TutorialTargets.NEURAL)?.let { return it }
        if (!editor.isNeuralLinking) return null
        return if (editor.previousCtrlClicked == from) ring(to) else ring(from)
    }

    /** Цепочка A -> B -> C -> D по первым четырём клеткам стадии: следующая непроведённая связь. */
    private fun chainLinks(stage: Stage, top: Window?): GuideTarget? {
        val cells = cellsNow().map { it.index }
        if (cells.size < 4) return linkCells(stage, top, null, null)
        val linked = linkedPairs()
        for (k in 0 until 3) {
            if (pairKey(cells[k], cells[k + 1]) !in linked) return linkCells(stage, top, cells[k], cells[k + 1])
        }
        return null
    }

    /** Цвет связи: «Цвет нейросвязи» → палитра → «Ok», связь новым цветом; потом снять связь — провести её ещё раз. */
    private fun colorLink(stage: Stage, top: Window?): GuideTarget? {
        if (top is ColorPicker) {
            return button(stage, top, if (top.pickedColor == top.colorInit) TutorialTargets.COLOR_PICKER else TutorialTargets.COLOR_OK)
        }
        val cells = cellsNow().map { it.index }
        val linked = linkedPairs()
        if (!tutorial.isDone(0)) {
            if (editor.linkColor == Color.CYAN) return if (top == null) button(stage, null, TutorialTargets.LINK_COLOR) else null
            for (i in cells.indices) for (j in i + 1 until cells.size) {
                if (pairKey(cells[i], cells[j]) !in linked) return linkCells(stage, top, cells[i], cells[j])
            }
            return null
        }
        // Снять связь: провести её ещё раз между теми же клетками.
        var a = -1; var b = -1
        editor.neuralLinkReplay.forEachInTick(editor.nextStageTick) { _, _, x, y -> if (a < 0 && x in cells && y in cells) { a = x; b = y } }
        return if (a >= 0) linkCells(stage, top, a, b) else null
    }

    /** Первая клетка типа [type] на текущей стадии. */
    private fun findType(type: String): Int? = cellsNow().firstOrNull { it.type == type }?.index

    /** Первый нейрон с формулой [formula] на текущей стадии. */
    private fun findNeuron(formula: String): Int? = cellsNow().firstOrNull {
        it.type == TutorialSteps.NEURON && editor.toEditorDataMapper.mapToEditorData(it.index).actual?.funActivation == formula
    }?.index

    private fun linkTypes(stage: Stage, top: Window?, from: (String) -> Boolean, to: (String) -> Boolean): GuideTarget? {
        val cells = cellsNow()
        return linkCells(stage, top, cells.firstOrNull { from(it.type) }?.index, cells.firstOrNull { to(it.type) }?.index)
    }

    /**
     * Клетки типа [type] (не меньше [need]) — делением, потом связь к каждой от нейрона с cos (у мышц — к той, к
     * которой ещё не идёт связь).
     */
    private fun feedFromCos(stage: Stage, top: Window?, type: String, need: Int): GuideTarget? {
        val count = cellsAtEnd(type)
        if (count < need) return makeCell(stage, top, type)
        val cos = findNeuron(TutorialSteps.COS)
        val linked = linkedPairs()
        val target = cellsNow().filter { it.type == type }.firstOrNull { cos == null || pairKey(cos, it.index) !in linked }?.index
        return linkCells(stage, top, cos, target ?: return null)
    }

    /** Сколько клеток типа [type] на последней стадии. */
    private fun cellsAtEnd(type: String): Int {
        var n = 0
        val list = editor.cellList
        editor.cellReplay.forEachInTick(editor.lastTick) { cellType, _, _, _, _, _ -> if (list[cellType.toInt()].key == type) n++ }
        return n
    }

    /** Сохранение: «Сохранить геном» → имя не «User genome» → «Сохранить и протестировать». */
    private fun save(stage: Stage, top: Window?): GuideTarget? {
        if (top == null) return button(stage, null, TutorialTargets.SAVE)
        val field = find(top, TutorialTargets.SAVE_NAME) as? TextField ?: return null
        if (field.text.isBlank() || field.text == DEFAULT_GENOME_NAME) return GuideTarget.Box(field)
        return button(stage, top, TutorialTargets.SAVE_TEST)
    }
}
