package io.github.some_example_name.old.features.editor

import io.github.some_example_name.old.editor.tutorial.EditorTutorial
import io.github.some_example_name.old.editor.tutorial.TutorialSkill
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.ui.Container
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisTable
import io.github.some_example_name.old.core.ui.makeStyledIconButton
import io.github.some_example_name.old.core.ui.setupTitleSize
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.features.simulation.HudIcons
import com.badlogic.gdx.Application
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.utils.Align
import com.kotcrab.vis.ui.widget.VisLabel
import com.kotcrab.vis.ui.widget.VisSlider
import com.kotcrab.vis.ui.widget.VisTextButton
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.currentTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.isNeuralLinking
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.isRightClick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.lastTick
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.linkColor
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer.symmetryManager
import io.github.some_example_name.old.editor.system.logic.CtrlY
import io.github.some_example_name.old.editor.system.logic.CtrlZ
import io.github.some_example_name.old.editor.system.logic.EditorLogicSystem
import io.github.some_example_name.old.editor.system.logic.GoToEndOfTimeLine
import io.github.some_example_name.old.editor.system.logic.GoToStartOfTimeLine
import io.github.some_example_name.old.editor.system.logic.NextTickButtonTap
import io.github.some_example_name.old.editor.system.logic.PrevTickButtonTap
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinkColor
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinking
import io.github.some_example_name.old.editor.system.logic.SetRepeatLastAction
import io.github.some_example_name.old.editor.system.logic.SetShowPhysicalLinks
import io.github.some_example_name.old.editor.system.logic.SetEditorShowBoundary
import io.github.some_example_name.old.editor.system.logic.SetEditorShowNeuralLinks
import io.github.some_example_name.old.editor.system.logic.SetEditorGenomeColors
import io.github.some_example_name.old.features.simulation.DebugOptions
import io.github.some_example_name.old.features.simulation.DebugOptionsDialog
import io.github.some_example_name.old.editor.system.logic.SetSymmetry
import io.github.some_example_name.old.editor.system.logic.TimeSlider
import io.github.some_example_name.old.editor.system.render.EditorRenderSystem
import io.github.some_example_name.old.editor.system.simulation.EditorSimulationSystem
import io.github.some_example_name.old.features.editor.dialog.SymmetryDialog
import io.github.some_example_name.old.core.ui.FlowAlignment
import io.github.some_example_name.old.core.ui.STYLE_BLACK
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.core.ui.globalVisTable
import io.github.some_example_name.old.core.ui.hint
import io.github.some_example_name.old.core.ui.visFlowRow
import io.github.some_example_name.old.core.ui.visLabel
import io.github.some_example_name.old.core.ui.visLeftArrowButton
import io.github.some_example_name.old.core.ui.visSelectBox
import io.github.some_example_name.old.core.ui.visSlider
import io.github.some_example_name.old.core.ui.visTable
import io.github.some_example_name.old.core.ui.visTextButton
import io.github.some_example_name.old.core.ui.visToggleButton

/**
 * Вёрстка редактора генома. Состояние редактора здесь не меняется: каждая кнопка
 * отдаёт команду в EditorLogicSystem.putUiCommand.
 */
class ComposeGenomeEditor {

    private val icons = HudIcons()
    private val textures = mutableListOf<Texture>()
    fun dispose() {
        icons.dispose()
        textures.forEach { it.dispose() }
    }

    var isProgrammaticChange = false

    lateinit var tickLabel: VisLabel
    lateinit var timeSlider: VisSlider

    lateinit var undoButton: VisTextButton
    lateinit var redoButton: VisTextButton

    /** Собранная вёрстка: при пересборке (смена размера окна) старая снимается со сцены. */
    private var rootTable: Actor? = null

    /** Обучение, если редактор открыт им: по нему гаснут кнопки ещё не показанных умений (TutorialGate.kt). */
    var tutorial: EditorTutorial? = null

    /** Кнопки и умения, которых они требуют. Пересобирается с вёрсткой; окно «Меню» дописывает свои. */
    private val gated = ArrayList<Pair<Actor, TutorialSkill>>()

    /** Кнопка требует умения [skill]; [target] — имя, по которому её подсвечивает обучение (TutorialTargets). */
    private fun <T : Actor> T.gate(skill: TutorialSkill, target: String? = null): T {
        gated += this to skill
        if (target != null) name = target
        return this
    }

    /** Погасить кнопки умений, которых обучение ещё не показало; вне обучения доступно всё. */
    fun applyTutorialGate() {
        val tutorial = tutorial
        for ((actor, skill) in gated) actor.setTutorialLocked(tutorial != null && !tutorial.allows(skill))
    }

    /** «Отменить» / «Повторить» доступны обучением (их ещё гасит пустая история — GenomeEditorScreen.render). */
    val undoAllowed: Boolean get() = tutorial?.allows(TutorialSkill.UNDO) != false

    fun composeGenomeEditor(
        stage: Stage,
        editorSimulationSystem: EditorSimulationSystem,
        editorLogicSystem: EditorLogicSystem,
        editorRenderSystem: EditorRenderSystem,
        /** Панель справа над полем (обучение); null — поле свободно целиком. */
        sidePanel: Actor? = null
    ) {
        // Ряд кнопок раскладывается по строкам один раз, по ширине окна в момент сборки
        // (visFlowRow), поэтому при смене размера окна вёрстка собирается заново.
        rootTable?.remove()
        textures.forEach { it.dispose() }
        textures.clear()
        gated.clear()
        val rootTable = globalVisTable {
            setFillParent(true)

            val compact = stage.width < 820.dp() || stage.height < 540.dp()
            // «Назад» всегда на экране, а не в окне «Меню» узкой вёрстки: выход искать в меню неудобно (отзыв тестера
            // 02.12.2026 с Galaxy Fold).
            val back: VisTable.() -> Unit = {
                visLeftArrowButton(onClick = {
                    stage.saveDialog(isGoToMenu = true, genomeName = editorSimulationSystem.getGenome().name, editorLogicSystem)
                }).hint(bundle.get("editor.hint.back"))
            }
            val tools: VisTable.() -> Unit = {
                visTextButton(bundle.get("button.saveGenome"), onClick = {
                    stage.saveDialog(isGoToMenu = false, genomeName = editorSimulationSystem.getGenome().name, editorLogicSystem)
                }).hint(bundle.get("editor.hint.save")).gate(TutorialSkill.SAVE, TutorialTargets.SAVE)

                visTextButton(bundle.get("button.neuralLinkColor"), onClick = {
                    stage.colorPickerDialog(
                        initColor = linkColor,
                        onFinished = { editorLogicSystem.putUiCommand(SetNeuralLinkColor(Color.rgba8888(it))) }
                    )
                }).hint(bundle.get("editor.hint.linkColor")).gate(TutorialSkill.LINK_COLOR, TutorialTargets.LINK_COLOR)

                visTextButton(bundle.get("button.symmetry"), onClick = {
                    SymmetryDialog(
                        current = symmetryManager.symmetryMode,
                        onApply = { editorLogicSystem.putUiCommand(SetSymmetry(it)) }
                    ).show(stage)
                }).hint(bundle.get("editor.hint.symmetry")).gate(TutorialSkill.SYMMETRY)

                // Кнопки для пальца: на ПК то же делают Ctrl и правая кнопка мыши. По вводу, а не по типу приложения —
                // в вебе на телефоне и на iOS они нужны так же, как на Android (о них говорит обучение).
                if (PlatformTuning.isTouchUi) {
                    visToggleButton(
                        text = bundle.get("button.neural-linking"),
                        checked = isNeuralLinking,
                        onCheckedChange = {
                            editorLogicSystem.putUiCommand(SetNeuralLinking(it))
                        }
                    ).hint(bundle.get("editor.hint.neuralLinking")).gate(TutorialSkill.NEURAL_LINKS, TutorialTargets.NEURAL)

                    visToggleButton(
                        text = bundle.get("button.performLastAction"),
                        checked = isRightClick,
                        onCheckedChange = {
                            editorLogicSystem.putUiCommand(SetRepeatLastAction(it))
                        }
                    ).hint(bundle.get("editor.hint.repeatLast")).gate(TutorialSkill.REPEAT, TutorialTargets.REPEAT)
                }

            }
            // Редактор рисует только отладочным режимом и без фильтров (только оригинал),
            // поэтому вместо фильтра — галочки отладки, как в симуляции, без заливки и физики.
            val options = makeStyledIconButton(icons.options, textures)
            options.name = "debug-options-button"
            options.imageCell.grow()
            options.pad(6.dp())
            options.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent?, actor: Actor?) {
                    DebugOptionsDialog(
                        game = game,
                        bundle = bundle,
                        state = DebugOptions(
                            showBoundary = editorRenderSystem.showBoundary,
                            showLinks = editorRenderSystem.showLinks,
                            showNeuralLinks = editorRenderSystem.showNeuralLinks,
                            fillAreas = false,
                            genomeColors = editorRenderSystem.genomeColors,
                            noTail = false,
                            noDeepKill = false
                        ),
                        onBoundary = { editorLogicSystem.putUiCommand(SetEditorShowBoundary(it)) },
                        onLinks = { editorLogicSystem.putUiCommand(SetShowPhysicalLinks(it)) },
                        onNeuralLinks = { editorLogicSystem.putUiCommand(SetEditorShowNeuralLinks(it)) },
                        onFillAreas = null,
                        onGenomeColors = { editorLogicSystem.putUiCommand(SetEditorGenomeColors(it)) },
                        onPhysics = null
                    ).showUnder(stage, options)
                }
            })
            options.hint(bundle.get("debugOptions.hint"))
            options.gate(TutorialSkill.OPTIONS)
            // Квадрат 48 dp своим размером: в ряду кнопок (visFlowRow) ячейке размер не задать.
            val optionsBox = Container(options).size(48.dp())

            visTable({ growX().pad(4.dp(), 4.dp(), 4.dp(), 56.dp()) }) {
                if (compact) {
                    back()
                    visTextButton(bundle.get("button.menu"), onClick = {
                        val column = VisTable()
                        val source = VisTable().apply(tools)
                        for (actor in source.children.toList()) {
                            column.add(actor).minWidth(0f).growX().pad(2.dp()).row()
                        }
                        applyTutorialGate()
                        val viewport = stage.viewport
                        val dialog = object : VisDialog(bundle.get("button.menu")) {
                            override fun getPrefWidth() = minOf(viewport.worldWidth - 8.dp(), 400.dp())
                            // По содержимому, но не выше 85% экрана (дальше — прокрутка). Раньше
                            // всегда 85%: на телефоне окно с пятью кнопками закрывало весь
                            // редактор, кнопки висели посередине пустоты (проверка вёрстки 28.11).
                            override fun getPrefHeight() = minOf(super.getPrefHeight(), viewport.worldHeight * .85f)
                        }
                        dialog.setupTitleSize(game)
                        val scroll = ScrollPane(column)
                        scroll.setScrollingDisabled(true, false)
                        dialog.contentTable.add(scroll).minSize(0f).grow()
                        dialog.closeOnEscape()
                        dialog.show(stage)
                        dialog.centerWindow()
                    }) { left() }.name = "editor-tools"
                    add(optionsBox)
                } else {
                    // Кнопка опций — последней в ряду: умещается — встаёт в ту же строку, нет —
                    // переносится вместе с остальными. Отдельной ячейкой после ряда она всегда
                    // уходила на новую строку: visFlowRow закрывает каждую свою строку row().
                    visFlowRow(maxWidth = stage.width - 128.dp()) {
                        back()
                        tools()
                        add(optionsBox)
                    }
                }
            }
            row()

            // Пустая ячейка ввод не перехватывает: нажатия идут в поле. Панель занимает
            // только свой размер и не налезает ни на кнопки, ни на шкалу времени.
            if (sidePanel != null) {
                add(sidePanel).minHeight(0f).fillY().expand().right().padRight(4.dp())
            }
            else add().expand().fill()
            row()

            visTable(
                cellInit = {
                    expandX().fillX().bottom()
                    pad(2.dp())
                }
            ) {
                defaults().pad(2.dp()).center()

                undoButton = visTextButton(bundle.get("button.undo"), onClick = {
                    editorLogicSystem.putUiCommand(CtrlZ)
                }).hint(bundle.get("editor.hint.undo")).gate(TutorialSkill.UNDO, TutorialTargets.UNDO)

                tickLabel = visLabel(text = "${bundle.get("button.tick")}0", textColor = Color.WHITE, align = Align.center) {
                    expandX().fillX()
                    center()
                }.hint(bundle.get("editor.hint.tick"))

                redoButton = visTextButton(bundle.get("button.redo"), onClick = {
                    editorLogicSystem.putUiCommand(CtrlY)
                }).hint(bundle.get("editor.hint.redo")).gate(TutorialSkill.UNDO, TutorialTargets.REDO)
            }

            row()

            visTable(
                cellInit = {
                    expandX().fillX().bottom()
                    pad(2.dp())
                }
            ) {
                defaults().pad(2.dp()).center()

                visTextButton("<<", onClick = {
                    editorLogicSystem.putUiCommand(GoToStartOfTimeLine)
                }) { width(48.dp()) }.hint(bundle.get("editor.hint.timelineStart")).gate(TutorialSkill.TIMELINE)

                visTextButton("<", onClick = {
                    editorLogicSystem.putUiCommand(PrevTickButtonTap)
                }) { width(48.dp()) }.hint(bundle.get("editor.hint.prevStage")).gate(TutorialSkill.TIMELINE, TutorialTargets.PREV_STAGE)

                timeSlider = visSlider(
                    min = 0f,
                    max = lastTick.toFloat(),
                    step = 1f,
                    value = currentTick.toFloat(),
                    onValueChange = { newValue ->
                        if (!isProgrammaticChange) {
                            editorLogicSystem.putUiCommand(
                                TimeSlider(value = newValue.toInt())
                            )
                        }
                    }
                ) {
                    minWidth(0f).growX()
                }.hint(bundle.get("editor.hint.timeline")).gate(TutorialSkill.TIMELINE)

                visTextButton(">", onClick = {
                    editorLogicSystem.putUiCommand(NextTickButtonTap)
                }) { width(48.dp()) }.hint(bundle.get("editor.hint.nextStage")).gate(TutorialSkill.TIMELINE, TutorialTargets.NEXT_STAGE)

                visTextButton(">>", onClick = {
                    editorLogicSystem.putUiCommand(GoToEndOfTimeLine)
                }) { width(48.dp()) }.hint(bundle.get("editor.hint.timelineEnd")).gate(TutorialSkill.TIMELINE, TutorialTargets.END)
            }
        }
        // Под окнами, а не поверх: при пересборке на открытый диалог вёрстка не ложится.
        stage.root.addActorAt(0, rootTable)
        this.rootTable = rootTable
        applyTutorialGate()
    }
}
