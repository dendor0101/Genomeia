package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Button
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox
import com.kotcrab.vis.ui.widget.VisTextField
import com.badlogic.gdx.scenes.scene2d.ui.Window
import com.badlogic.gdx.scenes.scene2d.utils.Disableable
import io.github.some_example_name.old.cells.base.Formulas
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.core.color_picker.ColorPicker
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.geometry.CellPlacement
import io.github.some_example_name.old.editor.system.control.LastActionType
import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.TutorialSteps
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import io.github.some_example_name.old.features.editor.dialog.ActionDialog
import io.github.some_example_name.old.features.editor.dialog.ActionDialogType
import io.github.some_example_name.old.features.editor.dialog.MutateOrDivideDialog
import io.github.some_example_name.old.systems.genomics.genome.DEFAULT_GENOME_NAME
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Что подсветить в этом кадре (TutorialHighlight рисует). [hint] — короткая надпись цветом подсветки рядом с ней: что
 * сделать с этим местом («Зажми Ctrl», «Впиши a = 5», «Выключи»); null — без надписи.
 */
sealed class GuideTarget(val hint: String?) {
    /** Кнопка, поле, список — рамка вокруг актёра. */
    class Box(val actor: Actor, hint: String? = null) : GuideTarget(hint)

    /** Пункт [index] раскрытого списка [box]. */
    class ListItem(val box: SelectBox<*>, val index: Int) : GuideTarget(null)

    /** Клетка на поле: центр и радиус в координатах поля. */
    class Ring(val x: Float, val y: Float, val r: Float, hint: String? = null) : GuideTarget(hint)

    /** Клетку тащить: кольцо и стрелка по направлению ([dx], [dy] — единичный). */
    class Drag(val x: Float, val y: Float, val r: Float, val dx: Float, val dy: Float) : GuideTarget(null)
}

/**
 * ПРОВОДНИК ОБУЧЕНИЯ: на каждом шаге — что нажать прямо сейчас (просьба автора 03.12.2026: «каждый дурак должен суметь
 * пройти гайд», даже не читая текст — глазами и нажатиями, как презентацию).
 *
 * Решение — по шагу и живому состоянию редактора: стадия, какие клетки на ней могут делиться и мутировать, где
 * полупрозрачные, что выбрано в открытом окне клетки (тип, формула, поля, цвет), открыт ли список, нажат ли Ctrl, какая
 * связь уже проведена. Подсвечивается только верхнее окно: под открытым выбором цвета окно клетки не подсвечивается.
 *
 * Режимы телефона (автор, 06.12.2026: «везде не забывать подсказывать отключать»): кнопка повтора последнего действия и
 * кнопка нейросвязей меняют смысл касания клетки. Где нужно обычное касание (окно клетки), проводник сначала подсвечивает
 * включённый режим с надписью «Выключи»; где нужен повтор или связь — выключенную кнопку с надписью «Включи». На ПК
 * режимов нет: повтор — правый клик, связь — пока зажат Ctrl, об этом говорят надписи у клетки.
 *
 * Только вид: читает состояние редактора и сцены, ничего не меняет — на геном, команды и повтор .bug не влияет. Цена —
 * обход клеток тела на кадр (десятки), на шагах связей — ещё попарные расстояния между ними (сотни) и проход по стадиям;
 * место для деления ищется только при смене стадии или генома.
 */
class TutorialGuide(private val tutorial: EditorTutorial) {

    private val editor = DIGenomeEditorContainer

    private val touch get() = PlatformTuning.isTouchUi

    // Надписи проводника: берутся из I18NBundle раз, при первом показе.
    private val hintOn by lazy { bundle.get("tutorial.hint.turnOn") }
    private val hintOff by lazy { bundle.get("tutorial.hint.turnOff") }
    private val hintCtrl by lazy { bundle.get("tutorial.hint.ctrl") }
    private val hintReleaseCtrl by lazy { bundle.get("tutorial.hint.releaseCtrl") }
    private val hintRightClick by lazy { bundle.get("tutorial.hint.rightClick") }
    private val hintUnlink by lazy { bundle.get("tutorial.hint.unlink") }
    private val hintName by lazy { bundle.get("tutorial.hint.name") }

    /** «Впиши a = 5» — по полю и числу; строка собирается, только пока окно с этим полем открыто. */
    private fun hintField(field: String, value: Float): String {
        val number = if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()
        return bundle.format("tutorial.hint.field", "$field = $number")
    }

    fun target(stage: Stage): GuideTarget? {
        val top = topWindow(stage)
        if (tutorial.isStepDone && tutorial.hasNextButton) {
            // Шаг пройден, а окно осталось открытым («Сохранить в файл» окно не закрывает) — сперва закрыть его: «Далее»
            // под ним (прохождение на эмуляторе 06.12.2026: на «Франкенштейне» не подсвечивалось ничего).
            if (top != null) return button(stage, top, TutorialTargets.NEXT_STEP) ?: closeButton(top)
            return button(stage, null, TutorialTargets.NEXT_STEP)
        }
        return when (tutorial.step.id) {
            "slider" -> button(stage, top, TutorialTargets.SLIDER)
            "stage_buttons" -> button(stage, top, if (tutorial.isDone(0)) TutorialTargets.PREV_STAGE else TutorialTargets.NEXT_STAGE)
            "end_buttons" -> button(stage, top, if (tutorial.isDone(0)) TutorialTargets.START else TutorialTargets.END)
            "save_test", "test_controller", "test_muscles", "test_antiphase" -> save(stage, top, andTest = true)
            "timeline" -> button(stage, top, TutorialTargets.NEXT_STAGE)
            "first_divide" -> makeCell(stage, top, type = null)
            "divide_leaf" -> makeCell(stage, top, type = TutorialSteps.LEAF)
            "repeat" -> repeatDivide(stage, top)
            "move" -> moveCell(stage, top)
            "undo" -> button(stage, top, if (tutorial.isDone(0)) TutorialTargets.REDO else TutorialTargets.UNDO)
            "mutate" -> when {
                !tutorial.isDone(0) -> mutateLeaf(stage, top)
                !tutorial.isDone(1) -> repeatOn(stage, top) { hint -> mutateAgain(stage, hint, recolor = false) }
                else -> seeResult(stage, top)
            }
            "color" -> when {
                !tutorial.isDone(0) -> changeColor(stage, top)
                !tutorial.isDone(1) -> repeatOn(stage, top) { hint -> repeatColor(stage, hint) }
                else -> seeResult(stage, top)
            }
            "remove" -> when {
                !tutorial.isDone(0) -> cancelMutation(stage, top)
                !tutorial.isDone(1) -> removeBranch(stage, top)
                !tutorial.isDone(2) -> repeatOn(stage, top) { hint -> latestGhost(stage, hint) }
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
                !tutorial.isDone(2) -> makeCell(stage, top, TutorialSteps.NEURON, formula = TutorialSteps.COS, a = COS_A, c = COS_C)
                else -> linkHere(stage, top, findNeuron(TutorialSteps.TIME), findNeuron(TutorialSteps.COS))
            }
            "muscles" -> if (!tutorial.isDone(0)) makeCell(stage, top, TutorialSteps.MUSCLE) else feedFromCos(stage, top, TutorialSteps.MUSCLE, need = 2)
            "antiphase" -> antiphase(stage, top)
            "chameleon" -> if (!tutorial.isDone(0)) makeCell(stage, top, TutorialSteps.CHAMELEON) else feedFromCos(stage, top, TutorialSteps.CHAMELEON, need = 1)
            "frankenstein" -> save(stage, top, andTest = false)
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
    private fun button(stage: Stage, top: Window?, name: String, hint: String? = null): GuideTarget? {
        val actor = find(top ?: stage.root, name) ?: return null
        return GuideTarget.Box(actor, hint)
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

    /** Крестик окна (VisWindow.addCloseButton кладёт его в строку заголовка); нет — null. */
    private fun closeButton(window: Window): GuideTarget? {
        val close = window.titleTable.children.firstOrNull { it is Button && visible(it) } ?: return null
        return GuideTarget.Box(close)
    }

    /** Кнопка-режим телефона (повтор, нейросвязи) с надписью; на ПК их нет — null. */
    private fun toggle(stage: Stage, name: String, hint: String): GuideTarget? {
        val actor = find(stage.root, name) as? Button ?: return null
        return GuideTarget.Box(actor, hint)
    }

    /**
     * На телефоне режим, который сейчас мешает обычному касанию клетки (нейросвязи, повтор), — выключить; null — ничего не
     * мешает. На ПК режимы не залипают: Ctrl держат, правой кнопкой кликают.
     */
    private fun modesOff(stage: Stage): GuideTarget? {
        if (!touch) return null
        if (editor.isNeuralLinking) toggle(stage, TutorialTargets.NEURAL, hintOff)?.let { return it }
        if (editor.isRightClick) toggle(stage, TutorialTargets.REPEAT, hintOff)?.let { return it }
        return null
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

    private fun ring(index: Int, hint: String? = null): GuideTarget {
        val p = editor.particleEntity
        return GuideTarget.Ring(p.x(index), p.y(index), p.radius[index], hint)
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
     * Без окна — сначала выключить мешающий режим, потом клетка, которая может поделиться; таких нет — на следующую стадию.
     */
    private fun makeCell(stage: Stage, top: Window?, type: String?, formula: String? = null, a: Float? = null, c: Float? = null): GuideTarget? {
        when (top) {
            is MutateOrDivideDialog -> return button(stage, top, TutorialTargets.DIVIDE)
            is ActionDialog -> {
                if (top.actionDialogType != ActionDialogType.DIVIDE) return null
                if (type != null) choose(stage, top, TutorialTargets.CELL_TYPE, type)?.let { return it }
                if (formula != null) choose(stage, top, TutorialTargets.FORMULA, formula)?.let { return it }
                val action = top.actionSystem.action
                // Что вписать — надписью у поля (автор, 06.12.2026: коэффициенты называть тогда, когда их вписывают).
                if (a != null && action.a != a) find(top, TutorialTargets.FIELD_A)?.let { return GuideTarget.Box(it, hintField("a", a)) }
                if (c != null && action.c != c) find(top, TutorialTargets.FIELD_C)?.let { return GuideTarget.Box(it, hintField("c", c)) }
                return button(stage, top, TutorialTargets.DIVIDE)
            }
            null -> {}
            else -> return null
        }
        modesOff(stage)?.let { return it }
        val cells = dividers()
        // Делит лучше лист или зигота: дочь рядом с ними точно видна.
        val pick = cells.firstOrNull { it.type == TutorialSteps.LEAF || it.type == TutorialSteps.ZYGOTE } ?: cells.firstOrNull()
        return pick?.let { ring(it.index) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /**
     * Повторить последнее действие. На телефоне — выключить нейросвязи и включить кнопку повтора; потом клетка, на которой
     * повтор сработает ([pick] — по шагу), на ПК — с надписью «Правый клик».
     */
    private fun repeatOn(stage: Stage, top: Window?, pick: (hint: String?) -> GuideTarget?): GuideTarget? {
        if (top != null) return null
        if (touch) {
            if (editor.isNeuralLinking) toggle(stage, TutorialTargets.NEURAL, hintOff)?.let { return it }
            if (!editor.isRightClick) toggle(stage, TutorialTargets.REPEAT, hintOn)?.let { return it }
        }
        return pick(if (touch) null else hintRightClick)
    }

    /**
     * Повтор деления (шаг «Повтор действия»): клетка, которая ещё может поделиться, — нет таких, на следующую стадию.
     * Засчитываются только деления: если последним было другое действие (игрок открывал окно клетки), сначала одно
     * деление листа через окно — его и повторять.
     */
    private fun repeatDivide(stage: Stage, top: Window?): GuideTarget? {
        if (editor.tryActionManager.defaultActionType != LastActionType.DIVIDE) return makeCell(stage, top, TutorialSteps.LEAF)
        return repeatOn(stage, top) { hint ->
            dividers().firstOrNull()?.let { ring(it.index, hint) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
        }
    }

    /**
     * Повтор мутации: клетка, которую она изменит. На шаге мутации — лист (станет Fat), на шаге цвета ([recolor]) —
     * клетка другого цвета, сперва того же типа: перекрасить, не меняя тип. Мутация видна на следующей стадии: с
     * последней — на стадию назад; подходящих клеток на стадии нет — на следующую.
     */
    private fun mutateAgain(stage: Stage, hint: String?, recolor: Boolean): GuideTarget? {
        if (editor.tryActionManager.defaultActionType != LastActionType.MUTATE) return null
        if (editor.currentTick >= editor.lastTick) return button(stage, null, TutorialTargets.PREV_STAGE)
        val action = editor.tryActionManager.defaultAction ?: return null
        val cells = mutable(null)
        fun colorOf(cell: CellAt) = editor.toEditorDataMapper.mapToEditorData(cell.index).actual?.color
        val pick = if (!recolor) {
            cells.firstOrNull { it.type == TutorialSteps.LEAF } ?: cells.firstOrNull { it.type != action.cellType }
        } else {
            cells.firstOrNull { it.type == action.cellType && colorOf(it) != action.color }
                ?: cells.firstOrNull { colorOf(it) != action.color }
        }
        return pick?.let { ring(it.index, hint) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /**
     * Перемещение: двигать можно полупрозрачную клетку на её стадии. На последней стадии их нет — «<» на стадию назад;
     * на нужной — кольцо и стрелка «тяни» от родителя наружу.
     */
    private fun moveCell(stage: Stage, top: Window?): GuideTarget? {
        if (top != null) return null
        // Короткое касание в режиме повтора поделило бы клетку вместо перетаскивания.
        modesOff(stage)?.let { return it }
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
        modesOff(stage)?.let { return it }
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
        modesOff(stage)?.let { return it }
        if (editor.currentTick >= editor.lastTick) return button(stage, null, TutorialTargets.PREV_STAGE)
        return mutable(null).firstOrNull()?.let { ring(it.index) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
    }

    /**
     * Повтор правки цвета — тем, чем её сделали: мутацию — на клетку другого цвета, деление с цветом — на клетку, которая
     * может поделиться, изменение — на полупрозрачную.
     */
    private fun repeatColor(stage: Stage, hint: String?): GuideTarget? = when (editor.tryActionManager.defaultActionType) {
        LastActionType.MUTATE -> mutateAgain(stage, hint, recolor = true)
        LastActionType.DIVIDE -> dividers().firstOrNull()?.let { ring(it.index, hint) } ?: button(stage, null, TutorialTargets.NEXT_STAGE)
        LastActionType.CHANGE -> latestGhost(stage, hint)
        else -> null
    }

    /** Правка сделана — на следующую стадию, посмотреть результат. */
    private fun seeResult(stage: Stage, top: Window?): GuideTarget? =
        if (top != null) null else button(stage, null, TutorialTargets.NEXT_STAGE)

    /**
     * Последняя стадия с полупрозрачными клетками: удаление там снимает меньше всего — у самых молодых веток нет
     * потомков. -1 — делений нет.
     */
    private fun latestGhostStage(): Int {
        for (t in editor.lastTick - 1 downTo 0) if (ghostsAt(t).isNotEmpty()) return t
        return -1
    }

    /** Кнопка шага к стадии [tick]; null — уже на ней. */
    private fun toStage(stage: Stage, tick: Int): GuideTarget? = when {
        editor.currentTick > tick -> button(stage, null, TutorialTargets.PREV_STAGE)
        editor.currentTick < tick -> button(stage, null, TutorialTargets.NEXT_STAGE)
        else -> null
    }

    /** Самая молодая полупрозрачная клетка (на её стадию — кнопкой). */
    private fun latestGhost(stage: Stage, hint: String?): GuideTarget? {
        val tick = latestGhostStage()
        if (tick < 0) return null
        toStage(stage, tick)?.let { return it }
        return ghostsNow().lastOrNull()?.let { ring(it, hint) }
    }

    /** Удалить ветку: к самой молодой полупрозрачной клетке, кольцо на ней, «Удалить». */
    private fun removeBranch(stage: Stage, top: Window?): GuideTarget? {
        when (top) {
            is ActionDialog -> return if (top.actionDialogType == ActionDialogType.CHANGE_REMOVE) button(stage, top, TutorialTargets.REMOVE) else null
            null -> {}
            else -> return null
        }
        modesOff(stage)?.let { return it }
        return latestGhost(stage, null)
    }

    /** Отменить мутацию: к ближайшей стадии, где клетка мутирует, кольцо на ней, «Мутировать» в выборе, «Отменить мутацию». */
    private fun cancelMutation(stage: Stage, top: Window?): GuideTarget? {
        when (top) {
            is MutateOrDivideDialog -> return button(stage, top, TutorialTargets.MUTATE)
            is ActionDialog -> return if (top.actionDialogType == ActionDialogType.MUTATION) button(stage, top, TutorialTargets.CANCEL_MUTATION) else null
            null -> {}
            else -> return null
        }
        modesOff(stage)?.let { return it }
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

    /**
     * Клетки взрослого тела (последняя стадия: там выросло всё) по порядку номеров. По ним проводник решает, что с чем
     * связать, а на какой стадии — [linkHere] и [unlinkHere]: игрок может стоять раньше, чем клетка появилась.
     */
    private fun bodyCells(): List<CellAt> {
        val out = ArrayList<CellAt>()
        val list = editor.cellList
        editor.cellReplay.forEachInTick(editor.lastTick) { cellType, index, genomeId, _, _, _ ->
            out += CellAt(index, genomeId, list[cellType.toInt()].key)
        }
        out.sortBy { it.index }
        return out
    }

    /** Сколько клеток типа [type] во взрослом теле. */
    private fun countAtEnd(type: String): Int = bodyCells().count { it.type == type }

    /** Пары клеток со связью во взрослом теле, без направления: связь, проведённая на любой стадии, тянется до конца. */
    private fun linkedPairs(): Set<Long> {
        val out = HashSet<Long>()
        editor.neuralLinkReplay.forEachInTick(editor.lastTick) { _, _, a, b -> out += pairKey(a, b) }
        return out
    }

    private fun pairKey(a: Int, b: Int): Long = (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()

    /** Откуда в клетку [to] приходит сигнал во взрослом теле (по направлению как в NeuralLinkManager). */
    private fun sourcesOf(to: Int): List<Int> {
        val out = ArrayList<Int>()
        editor.neuralLinkReplay.forEachInTick(editor.lastTick) { directed, _, a, b ->
            val from = if (directed) b else a
            val target = if (directed) a else b
            if (target == to) out += from
        }
        return out
    }

    /** Тик, который показывает стадию [tick]: на нём уже есть клетки и связи, сделанные на этой стадии. */
    private fun shownTick(tick: Int) = (tick + 1).coerceIn(0, editor.lastTick)

    /** Клетка [index] на стадии [tick] видна — живой или полупрозрачной (появляется на ней): с ней можно связать. */
    private fun cellVisibleAt(tick: Int, index: Int) = editor.cellReplay.getCellIndex(shownTick(tick), index) != null

    /** Связь [a] — [b] на стадии [tick] уже есть: провести её там ещё раз — значит снять. */
    private fun linkVisibleAt(tick: Int, a: Int, b: Int) = editor.neuralLinkReplay.findLink(shownTick(tick), a, b) != -1

    /**
     * Провести связь [from] → [to] там, где игрок стоит, если обе клетки на этой стадии уже видны — пусть полупрозрачными
     * (автор, 07.12.2026: «зачем переходить в конец, если можно в той же стадии»; раньше проводник уводил на последнюю
     * стадию перед связями к мышцам, «минусу» и хамелеону). Какая-то ещё не появилась — вперёд, к стадии, где видны обе:
     * клетки потом не пропадают, такая стадия всегда впереди.
     */
    private fun linkHere(stage: Stage, top: Window?, from: Int?, to: Int?): GuideTarget? {
        if (top == null && from != null && to != null) {
            val now = editor.currentTick
            if (!cellVisibleAt(now, from) || !cellVisibleAt(now, to)) {
                val at = (now + 1..editor.lastTick).firstOrNull { cellVisibleAt(it, from) && cellVisibleAt(it, to) }
                if (at != null) return toStage(stage, at)
            }
        }
        return linkCells(stage, top, from, to)
    }

    /**
     * Снять связь [a] — [b]: провести её ещё раз — там, где игрок стоит, если связь тут уже есть. Иначе — к ближайшей
     * стадии, где она есть (сначала вперёд): на стадии раньше связи тот же клик поставил бы вторую.
     */
    private fun unlinkHere(stage: Stage, top: Window?, a: Int, b: Int): GuideTarget? {
        if (top == null && !linkVisibleAt(editor.currentTick, a, b)) {
            val at = (editor.currentTick + 1..editor.lastTick).firstOrNull { linkVisibleAt(it, a, b) }
                ?: (editor.currentTick - 1 downTo 0).firstOrNull { linkVisibleAt(it, a, b) }
                ?: return null
            return toStage(stage, at)
        }
        return linkCells(stage, top, a, b, unlink = true)
    }

    /**
     * Провести связь [from] → [to] (или снять её — [unlink]: связь снимается, если провести её ещё раз). На телефоне —
     * сначала включить кнопку «Нейро-связи», на ПК — надпись «Зажми Ctrl» у источника (автор, 06.12.2026), пока Ctrl не
     * зажат. Потом кольцо на источнике, после касания источника — на приёмнике. Клеток нет на этой стадии — в конец.
     */
    private fun linkCells(stage: Stage, top: Window?, from: Int?, to: Int?, unlink: Boolean = false): GuideTarget? {
        if (top != null) return null
        if (from == null || to == null) {
            return if (editor.currentTick < editor.lastTick) button(stage, null, TutorialTargets.END) else null
        }
        if (touch) {
            if (!editor.isNeuralLinking) return toggle(stage, TutorialTargets.NEURAL, hintOn)
        } else if (!editor.isNeuralLinking) {
            return ring(from, hintCtrl)
        }
        // Выбран не тот источник: следующее касание провело бы связь от него. На телефоне выбор снимает выключение
        // кнопки, на ПК — отпущенный Ctrl (пока он зажат, клики идут цепочкой от прошлой клетки).
        val source = editor.previousCtrlClicked
        if (source != -1 && source != from) {
            return if (touch) toggle(stage, TutorialTargets.NEURAL, hintOff) else ring(source, hintReleaseCtrl)
        }
        val hint = if (unlink) hintUnlink else null
        return if (editor.previousCtrlClicked == from) ring(to, hint) else ring(from, hint)
    }

    /**
     * Клетки тела для учебных связей — без зиготы, по кругу вокруг неё: [outer] — внешнее кольцо (дальше половины самого
     * дальнего расстояния), [inner] — остальные, в каждом по углу. [near] — сколько между соседями самое большее: полтора
     * самого короткого расстояния между клетками (на шестиугольной сетке следующие за соседями стоят в √3 раза дальше).
     */
    private class BodyRing(val outer: List<Int>, val inner: List<Int>, val near: Float)

    /**
     * Связи обучения идут по краю тела между соседями, а не от зиготы (автор, 07.12.2026: раньше брались первые по номеру
     * клетки — зигота и её соседи: цепочка сходилась узелком у зиготы, и цветные связи все шли из неё). Позиции частиц
     * редактор не двигает — они одни на все стадии (CellReplay), поэтому круг считается по взрослому телу.
     */
    private fun bodyRing(): BodyRing? {
        val cells = bodyCells()
        val others = cells.filter { it.type != TutorialSteps.ZYGOTE }.map { it.index }
        if (others.size < 2) return null
        val p = editor.particleEntity
        val zygote = cells.firstOrNull { it.type == TutorialSteps.ZYGOTE }?.index
        var cx = 0f
        var cy = 0f
        if (zygote != null) {
            cx = p.x(zygote); cy = p.y(zygote)
        } else {
            for (i in others) { cx += p.x(i); cy += p.y(i) }
            cx /= others.size; cy /= others.size
        }
        fun fromCenter(i: Int) = hypot(p.x(i) - cx, p.y(i) - cy)
        fun angle(i: Int) = atan2(p.y(i) - cy, p.x(i) - cx)
        val far = others.maxOf(::fromCenter)
        var nearest = Float.MAX_VALUE
        for (i in others.indices) for (j in i + 1 until others.size) nearest = minOf(nearest, between(others[i], others[j]))
        return BodyRing(
            outer = others.filter { fromCenter(it) >= far * 0.5f }.sortedBy(::angle),
            inner = others.filter { fromCenter(it) < far * 0.5f }.sortedBy(::angle),
            near = nearest * 1.5f
        )
    }

    private fun between(a: Int, b: Int): Float {
        val p = editor.particleEntity
        return hypot(p.x(a) - p.x(b), p.y(a) - p.y(b))
    }

    /**
     * Цепочка из [size] клеток подряд по внешнему кольцу — самая короткая из таких, то есть соседи по краю тела. На кольце
     * меньше клеток — по всему кругу; клеток без зиготы не хватает — первые по номеру, с ней.
     */
    private fun edgeChain(size: Int): List<Int>? {
        val ring = bodyRing()
        val loop = when {
            ring == null -> null
            ring.outer.size >= size -> ring.outer
            ring.outer.size + ring.inner.size >= size -> ring.outer + ring.inner
            else -> null
        } ?: return bodyCells().map { it.index }.takeIf { it.size >= size }?.take(size)
        var best = 0
        var bestLength = Float.MAX_VALUE
        for (s in loop.indices) {
            var length = 0f
            for (k in 0 until size - 1) length += between(loop[(s + k) % loop.size], loop[(s + k + 1) % loop.size])
            if (length < bestLength) { bestLength = length; best = s }
        }
        return List(size) { loop[(best + it) % loop.size] }
    }

    /** Цепочка A -> B -> C -> D по краю тела ([edgeChain]): следующая непроведённая связь. */
    private fun chainLinks(stage: Stage, top: Window?): GuideTarget? {
        val chain = edgeChain(4) ?: return linkCells(stage, top, null, null)
        val linked = linkedPairs()
        for (k in 0 until 3) {
            if (pairKey(chain[k], chain[k + 1]) !in linked) return linkHere(stage, top, chain[k], chain[k + 1])
        }
        return null
    }

    /**
     * Пара для цветной связи: соседние клетки, у которых ещё нет связей, — следующие по кругу тела: связи расходятся по
     * краю, а не из одной клетки. Таких нет — любые несвязанные соседи без зиготы, потом любые две несвязанные клетки.
     */
    private fun freshPair(): Pair<Int, Int>? {
        val linked = linkedPairs()
        val ring = bodyRing()
        if (ring != null) {
            val busy = HashSet<Int>()
            editor.neuralLinkReplay.forEachInTick(editor.lastTick) { _, _, a, b -> busy += a; busy += b }
            val loop = ring.outer + ring.inner
            for (k in 0 until loop.size - 1) {
                val a = loop[k]; val b = loop[k + 1]
                if (a !in busy && b !in busy && between(a, b) <= ring.near) return a to b
            }
            for (i in loop.indices) for (j in i + 1 until loop.size) {
                val a = loop[i]; val b = loop[j]
                if (pairKey(a, b) !in linked && between(a, b) <= ring.near) return a to b
            }
        }
        val all = bodyCells().map { it.index }
        for (i in all.indices) for (j in i + 1 until all.size) if (pairKey(all[i], all[j]) !in linked) return all[i] to all[j]
        return null
    }

    /**
     * Цвет связи: «Цвет нейросвязи» (на узком экране — в окне «Меню») → палитра → «Ok», связи новым цветом между свободными
     * соседями ([freshPair]); потом снять все связи тела — и цепочку прошлого шага (автор, 07.12.2026), каждую там, где
     * она видна ([unlinkHere]).
     */
    private fun colorLink(stage: Stage, top: Window?): GuideTarget? {
        if (top is ColorPicker) {
            return button(stage, top, if (top.pickedColor == top.colorInit) TutorialTargets.COLOR_PICKER else TutorialTargets.COLOR_OK)
        }
        if (!tutorial.isDone(0)) {
            if (editor.linkColor == Color.CYAN) {
                if (top != null) return button(stage, top, TutorialTargets.LINK_COLOR)
                return button(stage, null, TutorialTargets.LINK_COLOR) ?: button(stage, null, TutorialTargets.EDITOR_MENU)
            }
            val pair = freshPair() ?: return null
            return linkHere(stage, top, pair.first, pair.second)
        }
        var from = -1
        var to = -1
        editor.neuralLinkReplay.forEachInTick(editor.lastTick) { directed, _, a, b ->
            if (from < 0) { from = if (directed) b else a; to = if (directed) a else b }
        }
        return if (from >= 0) unlinkHere(stage, top, from, to) else null
    }

    /** Формула нейрона [index] во взрослом теле — как её видят задания (OrganismSnapshot); null — клетка не нейрон. */
    private fun formulaAtEnd(index: Int): String? {
        val t = editor.lastTick
        val neural = editor.cellReplay.getNeuralIndexes(t, index)
        return editor.neuralReplay.getActivationFuncType(t, neural)?.let { Formulas.all()[it.toInt()].key }
    }

    /** Первый нейрон взрослого тела с формулой [formula]. */
    private fun findNeuron(formula: String): Int? =
        bodyCells().firstOrNull { it.type == TutorialSteps.NEURON && formulaAtEnd(it.index) == formula }?.index

    /** Нейрон-«минус» взрослого тела: y = ax + b с a < 0. */
    private fun findNegator(): Int? = bodyCells().firstOrNull {
        if (it.type != TutorialSteps.NEURON || formulaAtEnd(it.index) != TutorialSteps.LINEAR) return@firstOrNull false
        val t = editor.lastTick
        (editor.neuralReplay.getA(t, editor.cellReplay.getNeuralIndexes(t, it.index)) ?: 1f) < 0f
    }?.index

    private fun linkTypes(stage: Stage, top: Window?, from: (String) -> Boolean, to: (String) -> Boolean): GuideTarget? {
        val cells = bodyCells()
        return linkHere(stage, top, cells.firstOrNull { from(it.type) }?.index, cells.firstOrNull { to(it.type) }?.index)
    }

    /**
     * Клетки типа [type] (не меньше [need]) — делением, потом связь к каждой от нейрона с cos (к той, к которой ещё не идёт
     * связь) — на той стадии, где игрок стоит, если обе клетки там уже видны ([linkHere]).
     */
    private fun feedFromCos(stage: Stage, top: Window?, type: String, need: Int): GuideTarget? {
        if (countAtEnd(type) < need) return makeCell(stage, top, type)
        val cos = findNeuron(TutorialSteps.COS)
        val linked = linkedPairs()
        val target = bodyCells().filter { it.type == type }.firstOrNull { cos == null || pairKey(cos, it.index) !in linked }?.index
        return linkHere(stage, top, cos, target ?: return null)
    }

    /**
     * Противофаза: нейрон y = ax + b с a = -1, связь от cos к нему; мышца, которую перевернуть, — последняя по номеру:
     * прочие входы в неё снять, провести связь от «минуса». Если перевёрнутой стала единственная мышца с cos — к другой
     * мышце провести cos напрямую. Клетки — из взрослого тела: «минус», сделанный на другой стадии, не теряется (раньше
     * проводник искал на текущей и просил сделать второй), а связи — там, где игрок стоит ([linkHere], [unlinkHere]).
     */
    private fun antiphase(stage: Stage, top: Window?): GuideTarget? {
        val cos = findNeuron(TutorialSteps.COS)
        val neg = findNegator() ?: return makeCell(stage, top, TutorialSteps.NEURON, formula = TutorialSteps.LINEAR, a = -1f)
        val linked = linkedPairs()
        if (cos != null && pairKey(cos, neg) !in linked) return linkHere(stage, top, cos, neg)
        val muscles = bodyCells().filter { it.type == TutorialSteps.MUSCLE }.map { it.index }
        if (muscles.size < 2) return makeCell(stage, top, TutorialSteps.MUSCLE)
        val flipped = muscles.last()
        sourcesOf(flipped).firstOrNull { it != neg }?.let { return unlinkHere(stage, top, it, flipped) }
        if (pairKey(neg, flipped) !in linked) return linkHere(stage, top, neg, flipped)
        // Перевёрнутая готова. Другой мышце — качание cos напрямую и только его (вход от перевёрнутой погасил бы его).
        val straight = muscles.first()
        sourcesOf(straight).firstOrNull { it != cos }?.let { return unlinkHere(stage, top, it, straight) }
        return if (cos != null && pairKey(cos, straight) !in linked) linkHere(stage, top, cos, straight) else null
    }

    /**
     * Сохранение: («Меню» на узком экране →) «Сохранить геном» → имя не «User genome» → «Сохранить и протестировать»
     * ([andTest]: испытание в мире) или «Сохранить в файл» (конец обучения: в мир обучение уже не идёт).
     */
    private fun save(stage: Stage, top: Window?, andTest: Boolean): GuideTarget? {
        if (top == null) return button(stage, null, TutorialTargets.SAVE) ?: button(stage, null, TutorialTargets.EDITOR_MENU)
        // VisTextField, а не TextField libGDX: у VisUI своё поле, не наследник TextField. Прежнее «as? TextField» всегда
        // давало null, и в окне сохранения ничего не подсвечивалось (проверка на эмуляторе 06.12.2026).
        val field = find(top, TutorialTargets.SAVE_NAME) as? VisTextField ?: return button(stage, top, TutorialTargets.SAVE)
        if (field.text.isBlank() || field.text == DEFAULT_GENOME_NAME) return GuideTarget.Box(field, hintName)
        return button(stage, top, if (andTest) TutorialTargets.SAVE_TEST else TutorialTargets.SAVE_FILE)
    }

    private companion object {
        /** Нейрон cos шага «Часы»: частота и размах (их же называет текст шага). */
        const val COS_A = 5f
        const val COS_C = 1f
    }
}
