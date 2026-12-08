package io.github.some_example_name.old.editor.tutorial

import io.github.some_example_name.old.commands.GoBack
import io.github.some_example_name.old.commands.GoExit
import io.github.some_example_name.old.commands.GoReplace
import io.github.some_example_name.old.commands.GoSettings
import io.github.some_example_name.old.commands.GoSimulation
import io.github.some_example_name.old.commands.GoSupport
import io.github.some_example_name.old.commands.GoTutorial
import io.github.some_example_name.old.commands.GoTutorialContinue
import io.github.some_example_name.old.commands.NavigationCommands
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer

/**
 * СЕАНС ОБУЧЕНИЯ: одно прохождение через несколько экранов (автор, 06.12.2026: готовую рыбку испытывают в мире и
 * возвращаются в редактор). Экран редактора при «Сохранить и протестировать» уничтожается (GoReplace), поэтому
 * обучение живёт здесь, а не в экране.
 *
 * Сеанс меняют только команды навигации ([onNavigate], из NavigationCommandsManager) — повтор .bug проходит его так
 * же: GoTutorial начинает, GoSimulation с последнего шага редактора уводит обучение в мир, GoTutorialContinue
 * возвращает в редактор, уход куда-то ещё сеанс заканчивает.
 */
object TutorialSession {

    /** Идущее обучение; null — его нет. */
    var tutorial: EditorTutorial? = null
        private set

    /** Обучение идёт в мире: экран симуляции показывает его панель. */
    val inWorld: Boolean get() = tutorial?.step?.place == TutorialPlace.WORLD

    fun onNavigate(command: NavigationCommands) {
        val target = if (command is GoReplace) command.target else command
        when (target) {
            GoTutorial -> tutorial = EditorTutorial(TutorialSteps.all) {
                OrganismSnapshot.of(DIGenomeEditorContainer.cellEntity, DIGenomeEditorContainer.neuralLinkEntity)
            }
            is GoTutorialContinue -> if (tutorial?.enter(TutorialPlace.EDITOR) != true) tutorial = null
            is GoSimulation -> if (tutorial?.enter(TutorialPlace.WORLD) != true) tutorial = null
            // Поверх текущего экрана и обратно: обучение остаётся.
            GoSettings, GoSupport, GoBack, GoExit -> Unit
            else -> tutorial = null
        }
    }
}
