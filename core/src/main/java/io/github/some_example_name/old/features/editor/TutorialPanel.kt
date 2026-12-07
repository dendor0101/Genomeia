package io.github.some_example_name.old.features.editor

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.ui.Window
import com.badlogic.gdx.scenes.scene2d.utils.NinePatchDrawable
import com.kotcrab.vis.ui.widget.VisTable
import com.kotcrab.vis.ui.widget.VisTextButton
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import io.github.some_example_name.old.core.ui.boldMarkup
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.core.ui.h
import io.github.some_example_name.old.core.ui.hint
import io.github.some_example_name.old.core.ui.makeStyledNP
import io.github.some_example_name.old.core.ui.visLabel
import io.github.some_example_name.old.core.ui.visScrollPane
import io.github.some_example_name.old.core.ui.visTable
import io.github.some_example_name.old.core.ui.visTextButton
import io.github.some_example_name.old.core.ui.w
import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.LikenessBody
import io.github.some_example_name.old.editor.tutorial.TutorialFish
import io.github.some_example_name.old.editor.tutorial.TutorialLikeness
import com.badlogic.gdx.graphics.Texture
import com.kotcrab.vis.ui.widget.VisImage
import kotlin.math.min

/**
 * Панель обучения поверх редактора генома: текст шага, задания с прогрессом и «Далее».
 *
 * Панель только рисует [EditorTutorial] и отдаёт нажатия: «Далее» — командой
 * TutorialNextStep ([onNext]), «Завершить» на последнем шаге — выходом в меню ([onFinish]).
 *
 * Текст шага собирается только при смене шага, а на каждую команду редактора
 * (EditorTutorial.onChanged) пересобираются одни задания: иначе любой клик по полю
 * пересоздавал прокрутку текста и отбрасывал её в начало.
 */
class TutorialPanel(
    private val tutorial: EditorTutorial,
    private val onNext: () -> Unit,
    private val onFinish: () -> Unit
) {

    /** Сама панель. Редактор ставит её в среднюю строку вёрстки, между кнопками и временем. */
    val root: VisTable = VisTable(true)

    /**
     * Проход ввода к панели поверх модальных окон — см. [InputBridge]. Экран держит его
     * последним на сцене (GenomeEditorScreen.render).
     */
    val inputBridge: Actor = InputBridge()

    /**
     * Вертикальный экран (телефон в руке): панель сверху во всю ширину и не выше трети экрана
     * (ComposeGenomeEditor). Сбоку она там была узкой колонкой на полэкрана высотой и закрывала
     * поле, где растёт организм (отзыв автора 06.12.2026 со скриншотом телефона).
     *
     * Горизонтальный — справа сверху, не шире трети экрана и высотой по своему тексту (автор, тот же день): раньше она
     * брала до 56% ширины и всю высоту между кнопками, даже когда текста на три строки.
     */
    val isPortrait get() = h > w

    /** Не `width`: внутри лямбд DSL это имя берётся у таблицы-получателя (а там 0). */
    private val panelWidth
        // Вертикальный: 8 dp — отступы ячейки панели по бокам (ComposeGenomeEditor), 12 dp — поля фона панели.
        // Горизонтальный: треть экрана вместе с полями фона; 420 dp — предел строки на широком мониторе, длиннее
        // читать трудно.
        get() = if (isPortrait) w - 20.dp() else min(w / 3f - 12.dp(), 420.dp())

    fun resize() {
        composedStep = -1
        refresh()
    }

    private lateinit var footer: VisTable
    private lateinit var tasks: VisTable

    /** Шаг, для которого собран текст; -1 — ещё не собран. */
    private var composedStep = -1

    /**
     * Картинки задания со звёздочкой этого шага; освобождаются при смене шага и с панелью ([dispose]). Объявлены до
     * init: он собирает первый шаг, а поле ниже init было бы ещё null.
     */
    private val pictures = ArrayList<Texture>()

    init {
        refresh()
    }

    fun refresh() {
        if (composedStep != tutorial.stepIndex) composeStep()
        composeTasks()
    }

    fun dispose() {
        pictures.forEach { it.dispose() }
        pictures.clear()
    }

    /**
     * ЗАДАНИЕ СО ЗВЁЗДОЧКОЙ (автор, 06.12.2026): на шаге «Сигналы», где начинается сборка своего организма, — образец,
     * рыбка из начала обучения; на последнем шаге — образец, тело игрока и насколько оно похоже (TutorialLikeness).
     * Тело игрока — из редактора: обучение заканчивается там.
     */
    private fun VisTable.likeness(stepId: String) {
        if (stepId != "signals" && stepId != "finish") return
        val sample = TutorialFish.likenessBody()
        val pictureW = if (stepId == "finish") min((panelWidth - 40.dp()) / 2f, 180.dp()) else min(panelWidth - 20.dp(), 220.dp())
        val pictureH = pictureW / 2f
        fun picture(body: LikenessBody): Texture =
            likenessPicture(body, (pictureW * 2).toInt(), (pictureH * 2).toInt()).also { pictures += it }
        val yours = if (stepId == "finish") editorLikenessBody() else null
        visTable(cellInit = { padTop(6.dp()) }) {
            defaults().pad(2.dp())
            add(VisImage(picture(sample))).size(pictureW, pictureH)
            if (yours != null) add(VisImage(picture(yours))).size(pictureW, pictureH)
            row()
            visLabel(bundle.get("tutorial.likeness.sample"), textColor = MUTED, font = game.mediumFont)
            if (yours != null) visLabel(bundle.get("tutorial.likeness.yours"), textColor = MUTED, font = game.mediumFont)
        }
        row()
        if (yours != null) {
            val result = TutorialLikeness.compare(sample, yours)
            visLabel(bundle.format("tutorial.likeness.result", result.total), textColor = STAR, font = game.largeFont).setWrap(true)
            row()
            visLabel(bundle.format("tutorial.likeness.parts", result.cells, result.links, result.shape), textColor = MUTED).setWrap(true)
            row()
        }
    }

    private fun composeStep() {
        composedStep = tutorial.stepIndex
        val step = tutorial.step
        dispose()

        root.clearChildren()
        root.visTable(cellInit = { grow() }, backgroundColor = BACKGROUND) {
            pad(6.dp())
            // Полоса прокрутки видна сразу и всё время, пока текст шага не уместился целиком (автор, 06.12.2026): иначе
            // она проявлялась только при касании, и на телефоне никто не догадывался, что текст продолжается ниже.
            // Без forceScroll: уместился текст — полосы нет.
            visScrollPane({ width(panelWidth).minHeight(0f).growY() }, fadeScrollBars = false, scrollingDisabledX = true) {
                top()
                // Отступ слева: прокрутка режет по краю содержимого, и у «О» в «Обучение» мелким шрифтом срезался
                // край глифа (отзыв автора 03.12.2026).
                padLeft(4.dp())
                defaults().left().width(panelWidth - 20.dp())
                visLabel(bundle.format("tutorial.progress", tutorial.stepIndex + 1, tutorial.steps.size),
                    textColor = MUTED, font = game.mediumFont).setWrap(true)
                row()
                visLabel(bundle.get("tutorial." + step.id + ".title"), font = game.largeFont).setWrap(true)
                row()
                visLabel(boldMarkup(platformText("tutorial." + step.id + ".text"))).setWrap(true)
                row()
                likeness(step.id)
                tasks = visTable { }
            }.setForceScroll(false, false)
            row()
            footer = visTable { }
        }
        root.invalidateHierarchy()
    }

    private fun composeTasks() {
        val step = tutorial.step
        tasks.clearChildren()
        tasks.defaults().left()

        // Задания — в рамке: без неё они сливались с текстом шага.
        if (step.tasks.isNotEmpty()) {
            tasks.visTable(cellInit = { width(panelWidth - 16.dp()).padTop(8.dp()) }) {
                background = tasksFrame
                pad(10.dp(), 12.dp(), 10.dp(), 12.dp())
                defaults().left().growX()

                visLabel(bundle.get("tutorial.tasks"), textColor = MUTED, font = game.mediumFont)
                row()

                step.tasks.forEachIndexed { i, task ->
                    val done = tutorial.isDone(i)
                    val text = boldMarkup(platformFormat("tutorial.task.${task.id}", tutorial.progress(i), task.target))
                    visLabel(
                        (if (done) "+ " else "- ") + text,
                        textColor = if (done) DONE else STYLE_BEIGE
                    ) { padTop(4.dp()) }.setWrap(true)
                    row()
                }
            }
            tasks.row()
        }

        lateinit var next: VisTextButton
        footer.clearChildren()
        // Дальше обучение идёт на другом экране: туда ведёт кнопка экрана, о которой говорит текст шага, а не «Далее».
        if (!tutorial.hasNextButton) {
            tasks.invalidateHierarchy()
            return
        }
        next = footer.visTextButton(
            bundle.get(if (tutorial.isLastStep) "tutorial.finish" else "tutorial.next"),
            onClick = {
                if (next.isDisabled) return@visTextButton
                if (tutorial.isLastStep) onFinish() else onNext()
            }
        ) { padTop(4.dp()).width(panelWidth).expandX().right() }
        next.name = io.github.some_example_name.old.editor.tutorial.TutorialTargets.NEXT_STEP
        next.isDisabled = !tutorial.isStepDone
        if (next.isDisabled) next.hint(bundle.get("tutorial.next.locked"))

        tasks.invalidateHierarchy()
    }

    /**
     * Невидимый актёр поверх всех окон сцены: нажатие, наведение и колесо над панелью он
     * отдаёт панели, если над этим местом нет окна.
     *
     * Диалоги редактора модальные: модальное окно забирает себе любое нажатие мимо себя,
     * и панель, лежащая под ним, не прокручивалась, пока окно открыто. Делать окна
     * немодальными нельзя — клик мимо окна попал бы в поле и изменил геном. Мост же
     * пропускает только то, что над самой панелью, а то, что над окном, оставляет окну.
     *
     * Цена — один обход детей корня сцены на событие ввода (их единицы), рисовать нечего.
     */
    private inner class InputBridge : Actor() {
        private val point = Vector2()

        override fun hit(x: Float, y: Float, touchable: Boolean): Actor? {
            val stage = stage ?: return null
            // Мост лежит в корне сцены без сдвига: x, y — координаты сцены.
            for (child in stage.root.children) {
                if (child is Window && child.isVisible &&
                    x >= child.x && x < child.x + child.width && y >= child.y && y < child.y + child.height
                ) return null
            }
            if (root.stage == null) return null
            root.stageToLocalCoordinates(point.set(x, y))
            return root.hit(point.x, point.y, touchable)
        }
    }

    /**
     * Текст для своего ввода: на сенсорном экране — вариант `<ключ>.touch`, если он есть, иначе общий (он же — для ПК).
     * Отзыв тестера 02.12.2026: на телефоне указания «На ПК: …» только сбивали. В вебе ввод определяет браузер
     * (PlatformTuning.isTouchUi).
     */
    private fun platformKey(key: String): String {
        if (!PlatformTuning.isTouchUi) return key
        val touch = "$key.touch"
        return if (runCatching { bundle.get(touch) }.isSuccess) touch else key
    }

    private fun platformText(key: String): String = bundle.get(platformKey(key))

    private fun platformFormat(key: String, vararg args: Any): String = bundle.format(platformKey(key), *args)

    private companion object {
        val BACKGROUND = Color(0.08f, 0.09f, 0.10f, 0.88f)
        val MUTED = Color(0.65f, 0.62f, 0.56f, 1f)
        val DONE = Color(0.55f, 0.85f, 0.45f, 1f)

        /** Итог задания со звёздочкой — золотом. */
        val STAR = Color(1f, 0.84f, 0.35f, 1f)

        /** Рамка заданий. Одна на процесс, как фон всплывающих подсказок (hoverPopup). */
        val tasksFrame: NinePatchDrawable by lazy {
            makeStyledNP(
                fill = Color(0.12f, 0.13f, 0.14f, 1f),
                border = Color(STYLE_BEIGE).also { it.a = 0.6f },
                textures = mutableListOf()
            )
        }
    }
}
