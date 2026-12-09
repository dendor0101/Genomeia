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
import io.github.some_example_name.old.core.ui.makeTintedIconButton
import io.github.some_example_name.old.core.ui.STYLE_BEIGE
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Button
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
import io.github.some_example_name.old.editor.system.logic.SetEditorShowFinalStage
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

/**
 * Вёрстка редактора генома. Состояние редактора здесь не меняется: каждая кнопка
 * отдаёт команду в EditorLogicSystem.putUiCommand.
 */
class ComposeGenomeEditor {

    private val icons = HudIcons()
    private val editorIcons = EditorIcons()
    private val textures = mutableListOf<Texture>()
    fun dispose() {
        icons.dispose()
        editorIcons.dispose()
        textures.forEach { it.dispose() }
    }

    var isProgrammaticChange = false

    lateinit var tickLabel: VisLabel
    lateinit var timeSlider: VisSlider

    lateinit var undoButton: Button
    lateinit var redoButton: Button

    /** Кнопки-режимы для пальца (на ПК их нет): повтор последнего действия и нейросвязи. */
    private var repeatToggle: Button? = null
    private var neuralToggle: Button? = null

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

    /**
     * Погасить кнопки умений, которых обучение ещё не показало; вне обучения доступно всё. Включённый режим (повтор,
     * нейросвязи) не гаснет: выключить его можно всегда (TutorialGate.skillOf), иначе он залип бы на шаге, где закрыт.
     */
    fun applyTutorialGate() {
        val tutorial = tutorial
        for ((actor, skill) in gated) {
            val on = actor is Button && (actor === repeatToggle || actor === neuralToggle) && actor.isChecked
            actor.setTutorialLocked(tutorial != null && !tutorial.allows(skill) && !on)
        }
    }

    /**
     * «Отменить» / «Вернуть» доступны обучением (их ещё гасит пустая история — GenomeEditorScreen.render). На шаге отмены
     * — по очереди: сначала отмены, потом возвраты (EditorTutorial.allowsHistory).
     */
    val undoAllowed: Boolean get() = tutorial?.let { it.allows(TutorialSkill.UNDO) && it.allowsHistory(redo = false) } != false
    val redoAllowed: Boolean get() = tutorial?.let { it.allows(TutorialSkill.UNDO) && it.allowsHistory(redo = true) } != false

    /**
     * Кнопки-режимы показывают состояние редактора: его меняют и команды мимо кнопки (повтор .bug, выход из режима при
     * смене шага), а запрещённое обучением нажатие не меняет вовсе. Без событий: иначе снова ушла бы команда.
     */
    fun syncModes() {
        repeatToggle?.let { if (it.isChecked != isRightClick) it.isChecked = isRightClick }
        neuralToggle?.let { if (it.isChecked != isNeuralLinking) it.isChecked = isNeuralLinking }
    }

    /** Кнопка-значок 48 dp: [onClick] — по нажатию (недоступная не нажимается). */
    private fun VisTable.iconButton(icon: TextureRegion, tint: Color, onClick: () -> Unit): Button {
        val button = makeTintedIconButton(icon, textures, tint)
        button.imageCell.grow()
        button.pad(7.dp())
        button.addListener(object : ChangeListener() {
            override fun changed(event: ChangeEvent?, actor: Actor?) = onClick()
        })
        add(button).size(48.dp())
        return button
    }

    /** Кнопка-режим 48 dp: включена — на подсвеченной подложке; [onChange] — новое состояние от нажатия игрока. */
    private fun VisTable.modeToggle(icon: TextureRegion, tint: Color, checked: Boolean, onChange: (Boolean) -> Unit): Button {
        val button = makeTintedIconButton(icon, textures, tint, toggle = true)
        button.imageCell.grow()
        button.pad(6.dp())
        button.isChecked = checked
        // Состояние ставит syncModes без события: событие — только от нажатия.
        button.setProgrammaticChangeEvents(false)
        button.addListener(object : ChangeListener() {
            override fun changed(event: ChangeEvent?, actor: Actor?) = onChange(button.isChecked)
        })
        add(button).size(48.dp())
        return button
    }

    fun composeGenomeEditor(
        stage: Stage,
        editorSimulationSystem: EditorSimulationSystem,
        editorLogicSystem: EditorLogicSystem,
        editorRenderSystem: EditorRenderSystem,
        /** Панель над полем (обучение); null — поле свободно целиком. */
        sidePanel: Actor? = null,
        /** Вертикальный экран: панель сверху во всю ширину и не выше трети экрана, а не справа. */
        sidePanelOnTop: Boolean = false
    ) {
        // Ряд кнопок раскладывается по строкам один раз, по ширине окна в момент сборки
        // (visFlowRow), поэтому при смене размера окна вёрстка собирается заново.
        rootTable?.remove()
        textures.forEach { it.dispose() }
        textures.clear()
        gated.clear()
        repeatToggle = null
        neuralToggle = null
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
                // Режимы для пальца (повтор, нейросвязи) — не здесь, а внизу значками, у «Отменить»: в окне «Меню»
                // телефона их не находили (автор, 06.12.2026).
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
                            noDeepKill = false,
                            finalStage = editorRenderSystem.showFinalStage
                        ),
                        onBoundary = { editorLogicSystem.putUiCommand(SetEditorShowBoundary(it)) },
                        onLinks = { editorLogicSystem.putUiCommand(SetShowPhysicalLinks(it)) },
                        onNeuralLinks = { editorLogicSystem.putUiCommand(SetEditorShowNeuralLinks(it)) },
                        onFillAreas = null,
                        onGenomeColors = { editorLogicSystem.putUiCommand(SetEditorGenomeColors(it)) },
                        onPhysics = null,
                        onFinalStage = { editorLogicSystem.putUiCommand(SetEditorShowFinalStage(it)) }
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
                        // «Меню» — только выбор: кнопка в нём открывает своё окно (сохранение, цвет, симметрия), а
                        // само меню закрывается. Раньше оно оставалось открытым под выбранным окном и после него
                        // закрывало поле, а крестика у него нет.
                        for (actor in column.children) actor.addListener(object : ChangeListener() {
                            override fun changed(event: ChangeEvent?, actor: Actor?) { dialog.hide() }
                        })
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
            if (sidePanel != null && sidePanelOnTop) {
                // Высота — по тексту шага, но не больше трети экрана: длинный текст прокручивается внутри.
                add(sidePanel).minHeight(0f).maxHeight(stage.height / 3f).growX().top().padLeft(4.dp()).padRight(4.dp())
                row()
                add().expand().fill()
            } else if (sidePanel != null) {
                // Горизонтальный экран: справа сверху, высотой по тексту шага, а не на всю высоту между кнопками. Без
                // растяжки ячейка всё равно не даст панели больше свободной высоты: длинный текст прокручивается внутри.
                add(sidePanel).minHeight(0f).expand().top().right().padRight(4.dp())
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

                // Загнутые стрелки, как в любых программах: отменить — красная, вернуть — зелёная (автор, 06.12.2026).
                undoButton = iconButton(editorIcons.undo, UNDO_COLOR) {
                    editorLogicSystem.putUiCommand(CtrlZ)
                }.hint(bundle.get("editor.hint.undo")).gate(TutorialSkill.UNDO, TutorialTargets.UNDO)

                redoButton = iconButton(editorIcons.redo, REDO_COLOR) {
                    editorLogicSystem.putUiCommand(CtrlY)
                }.hint(bundle.get("editor.hint.redo")).gate(TutorialSkill.UNDO, TutorialTargets.REDO)

                tickLabel = visLabel(text = "${bundle.get("button.tick")}0", textColor = Color.WHITE, align = Align.center) {
                    expandX().fillX()
                    center()
                }.hint(bundle.get("editor.hint.tick"))

                // Режимы для пальца: на ПК то же делают правая кнопка мыши и Ctrl. По вводу, а не по типу приложения —
                // в вебе на телефоне и на iOS они нужны так же, как на Android (о них говорит обучение).
                if (PlatformTuning.isTouchUi) {
                    repeatToggle = modeToggle(editorIcons.repeat, STYLE_BEIGE, isRightClick) {
                        editorLogicSystem.putUiCommand(SetRepeatLastAction(it))
                    }.hint(bundle.get("editor.hint.repeatLast")).gate(TutorialSkill.REPEAT, TutorialTargets.REPEAT)

                    neuralToggle = modeToggle(editorIcons.neural, Color.WHITE, isNeuralLinking) {
                        // Кнопка остаётся включённой — связи парой касаний, а не цепочкой (SetNeuralLinking.pairs).
                        editorLogicSystem.putUiCommand(SetNeuralLinking(it, pairs = true))
                    }.hint(bundle.get("editor.hint.neuralLinking")).gate(TutorialSkill.NEURAL_LINKS, TutorialTargets.NEURAL)
                }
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
                }) { width(48.dp()) }.hint(bundle.get("editor.hint.timelineStart")).gate(TutorialSkill.TIMELINE, TutorialTargets.START)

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
                }.hint(bundle.get("editor.hint.timeline")).gate(TutorialSkill.TIMELINE, TutorialTargets.SLIDER)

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

    private companion object {
        /** «Отменить» — красная, «Вернуть» — зелёная (автор, 06.12.2026). Приглушённые, под бежевые рамки кнопок. */
        val UNDO_COLOR = Color(0.95f, 0.42f, 0.38f, 1f)
        val REDO_COLOR = Color(0.45f, 0.86f, 0.45f, 1f)
    }
}
