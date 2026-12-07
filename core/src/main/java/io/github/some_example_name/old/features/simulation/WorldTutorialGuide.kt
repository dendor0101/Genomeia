package io.github.some_example_name.old.features.simulation

import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Button
import com.badlogic.gdx.scenes.scene2d.ui.Window
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import io.github.some_example_name.old.editor.tutorial.TutorialTask
import io.github.some_example_name.old.features.editor.GuideTarget

/**
 * Проводник обучения в мире (как TutorialGuide в редакторе): что нажать сейчас на шагах испытания. Только вид — читает
 * сцену, ничего не меняет.
 *
 * - Удержание W ([TutorialTask.Hold]) — когда задания до него сделаны: на телефоне кнопка клавиш, потом сама W с
 *   надписью «Держи 2 секунды». На ПК W жмут на клавиатуре — без подсветки, об этом говорит текст шага.
 * - Задания шага сделаны, а дальше обучение идёт в редакторе — «Меню», потом «Назад в редактор».
 *
 * Посадку не подсвечивает: «нажми на пустое место» — это весь мир. Приближение камеры — тоже.
 */
class WorldTutorialGuide(private val tutorial: EditorTutorial) {

    private val hintHold by lazy { bundle.get("tutorial.hint.holdW") }

    fun target(stage: Stage): GuideTarget? {
        val top = topWindow(stage)
        if (tutorial.isStepDone) {
            if (tutorial.hasNextButton) return box(top ?: stage.root, TutorialTargets.NEXT_STEP)
            return if (top != null) box(top, TutorialTargets.WORLD_EXIT) else box(stage.root, TutorialTargets.WORLD_MENU)
        }
        val tasks = tutorial.step.tasks
        val hold = tasks.indexOfFirst { it is TutorialTask.Hold }
        if (hold < 0 || tutorial.isDone(hold) || (0 until hold).any { !tutorial.isDone(it) }) return null
        if (!PlatformTuning.isTouchUi || top != null) return null
        val keys = find(stage.root, TutorialTargets.WORLD_KEYS) as? Button
        if (keys != null && !keys.isChecked) return GuideTarget.Box(keys)
        return box(stage.root, TutorialTargets.WORLD_KEY_W, hintHold)
    }

    private fun box(root: Group, name: String, hint: String? = null): GuideTarget? = find(root, name)?.let { GuideTarget.Box(it, hint) }

    private fun find(root: Group, name: String): Actor? {
        val actor = root.findActor<Actor>(name) ?: return null
        var a: Actor? = actor
        while (a != null) {
            if (!a.isVisible) return null
            a = a.parent
        }
        return actor
    }

    /** Верхнее видимое окно сцены: подсвечивается только в нём. */
    private fun topWindow(stage: Stage): Window? {
        val children = stage.root.children
        for (k in children.size - 1 downTo 0) {
            val a = children[k]
            if (a is Window && a.isVisible) return a
        }
        return null
    }
}
