package io.github.some_example_name.old.editor.tutorial

import io.github.some_example_name.old.editor.system.logic.CtrlY
import io.github.some_example_name.old.editor.system.logic.CtrlZ
import io.github.some_example_name.old.editor.system.logic.DivideDialog
import io.github.some_example_name.old.editor.system.logic.ExportGenome
import io.github.some_example_name.old.editor.system.logic.GoToEndOfTimeLine
import io.github.some_example_name.old.editor.system.logic.GoToStartOfTimeLine
import io.github.some_example_name.old.editor.system.logic.MutateDialog
import io.github.some_example_name.old.editor.system.logic.NextTickButtonTap
import io.github.some_example_name.old.editor.system.logic.PanScreen
import io.github.some_example_name.old.editor.system.logic.PrevTickButtonTap
import io.github.some_example_name.old.editor.system.logic.SaveGenome
import io.github.some_example_name.old.editor.system.logic.SetEditorGenomeColors
import io.github.some_example_name.old.editor.system.logic.SetEditorShowFinalStage
import io.github.some_example_name.old.editor.system.logic.SetEditorShowBoundary
import io.github.some_example_name.old.editor.system.logic.SetEditorShowNeuralLinks
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinkColor
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinking
import io.github.some_example_name.old.editor.system.logic.SetRepeatLastAction
import io.github.some_example_name.old.editor.system.logic.SetShowPhysicalLinks
import io.github.some_example_name.old.editor.system.logic.SetSymmetry
import io.github.some_example_name.old.editor.system.logic.ShowChangeRemoveDialog
import io.github.some_example_name.old.editor.system.logic.ShowDivideDialog
import io.github.some_example_name.old.editor.system.logic.ShowMutateDialog
import io.github.some_example_name.old.editor.system.logic.ShowMutateOrDivideDialog
import io.github.some_example_name.old.editor.system.logic.TapScreen
import io.github.some_example_name.old.editor.system.logic.TimeSlider
import io.github.some_example_name.old.editor.system.logic.TryToCancelMutation
import io.github.some_example_name.old.editor.system.logic.TryToChange
import io.github.some_example_name.old.editor.system.logic.TryToDivide
import io.github.some_example_name.old.editor.system.logic.TryToMutate
import io.github.some_example_name.old.editor.system.logic.TryToRemove
import io.github.some_example_name.old.editor.system.logic.UiEditorCommands
import io.github.some_example_name.old.editor.system.logic.UiScreenCommands
import io.github.some_example_name.old.editor.system.logic.ZoomCamera

/**
 * ЗАПРЕТ НЕПОКАЗАННОГО В ОБУЧЕНИИ (просьба автора 02.12.2026 по отзыву тестера: новичок нажимал кнопки и клетки,
 * о которых обучение ещё не рассказало, и терялся — окно «Изменить / Удалить» на шаге деления, перекрестья повтора,
 * отмена мутации, которую не нашёл).
 *
 * Каждый шаг открывает свои умения ([TutorialStep.unlocks]); можно только то, что открыли пройденные шаги и
 * текущий. На последнем шаге и вне обучения можно всё.
 *
 * Проверка — в обработчике команд редактора (EditorLogicSystem.putUiCommand) по [blocks]: одна на кнопки, жесты и
 * горячие клавиши, и повтор .bug проходит её так же, как игрок, — шаг обучения набирается из тех же команд. Экран
 * дополнительно гасит кнопки закрытых умений (серые, неактивные) и подсвечивает то, что нужно нажать сейчас
 * (features/editor/TutorialGuide.kt).
 */
enum class TutorialSkill {
    CAMERA, TIMELINE, DIVIDE, REPEAT, MOVE, SYMMETRY, UNDO, MUTATE, CELL_COLOR, CHANGE_REMOVE,
    NEURAL_LINKS, LINK_COLOR, SAVE,

    /** Окно «Опции» (вид поля): обучение о нём не рассказывает — открывается только на последнем шаге. */
    OPTIONS,
}

/** Умение, нужное команде редактора; null — команде можно всегда (касание, конец жеста, «Далее»). */
fun skillOf(command: UiEditorCommands, grabbingCell: Boolean): TutorialSkill? = when (command) {
    is PanScreen -> if (grabbingCell) TutorialSkill.MOVE else TutorialSkill.CAMERA
    is ZoomCamera -> TutorialSkill.CAMERA
    PrevTickButtonTap, NextTickButtonTap, GoToEndOfTimeLine, GoToStartOfTimeLine, is TimeSlider -> TutorialSkill.TIMELINE
    // Касание клетки: с Ctrl (или в режиме нейросвязей) — связь, правой кнопкой — повтор, левой — окно клетки.
    is TapScreen -> when {
        command.isCtrl -> TutorialSkill.NEURAL_LINKS
        !command.isLeft -> TutorialSkill.REPEAT
        else -> TutorialSkill.DIVIDE
    }
    is DivideDialog, is TryToDivide -> TutorialSkill.DIVIDE
    is MutateDialog, is TryToMutate -> TutorialSkill.MUTATE
    is TryToRemove, is TryToChange, is TryToCancelMutation -> TutorialSkill.CHANGE_REMOVE
    CtrlZ, CtrlY -> TutorialSkill.UNDO
    is SetSymmetry -> TutorialSkill.SYMMETRY
    // Выключить режим можно всегда: иначе он мог бы застрять включённым.
    is SetNeuralLinking -> if (command.enabled) TutorialSkill.NEURAL_LINKS else null
    is SetRepeatLastAction -> if (command.enabled) TutorialSkill.REPEAT else null
    is SetNeuralLinkColor -> TutorialSkill.LINK_COLOR
    is SaveGenome, is ExportGenome -> TutorialSkill.SAVE
    is SetShowPhysicalLinks, is SetEditorShowBoundary, is SetEditorShowNeuralLinks, is SetEditorGenomeColors,
    is SetEditorShowFinalStage -> TutorialSkill.OPTIONS
    else -> null
}

/** Умение, нужное окну, которое открывает касание клетки. */
fun skillOf(dialog: UiScreenCommands): TutorialSkill = when (dialog) {
    is ShowChangeRemoveDialog -> TutorialSkill.CHANGE_REMOVE
    is ShowMutateDialog -> TutorialSkill.MUTATE
    is ShowMutateOrDivideDialog, is ShowDivideDialog -> TutorialSkill.DIVIDE
}

/** Имена кнопок, которые подсвечивает обучение. */
object TutorialTargets {
    const val NEXT_STEP = "tutorial-next"
    const val NEXT_STAGE = "tutorial-next-stage"
    const val UNDO = "tutorial-undo"
    const val REDO = "tutorial-redo"
    const val REPEAT = "tutorial-repeat"
    const val NEURAL = "tutorial-neural"
    const val LINK_COLOR = "tutorial-link-color"
    const val SAVE = "tutorial-save"
    const val SAVE_FILE = "tutorial-save-file"
    const val DIVIDE = "tutorial-divide"
    const val MUTATE = "tutorial-mutate"
    const val CELL_COLOR = "tutorial-cell-color"
    const val REMOVE = "tutorial-remove"
    const val CANCEL_MUTATION = "tutorial-cancel-mutation"
    const val PREV_STAGE = "tutorial-prev-stage"
    const val END = "tutorial-end"
    const val CHANGE = "tutorial-change"
    const val CELL_TYPE = "tutorial-cell-type"
    const val FORMULA = "tutorial-formula"
    const val FIELD_A = "tutorial-field-a"
    const val FIELD_C = "tutorial-field-c"
    const val COLOR_PICKER = "tutorial-color-picker"
    const val COLOR_OK = "tutorial-color-ok"
    const val SAVE_NAME = "tutorial-save-name"
    const val SAVE_TEST = "tutorial-save-test"
    const val SLIDER = "tutorial-slider"
    const val START = "tutorial-start"

    /** «Меню» узкой вёрстки редактора: в нём «Сохранить геном». */
    const val EDITOR_MENU = "editor-tools"

    // Мир (WorldTutorialGuide).
    const val WORLD_MENU = "tutorial-world-menu"
    const val WORLD_EXIT = "tutorial-world-exit"
    const val WORLD_KEYS = "tutorial-world-keys"
    const val WORLD_KEY_W = "tutorial-world-key-w"
}
