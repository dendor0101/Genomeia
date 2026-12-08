package io.github.some_example_name.old.editor.tutorial

import com.badlogic.gdx.graphics.Color
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.system.logic.UiEditorCommands
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.editor.system.logic.GoToEndOfTimeLine
import io.github.some_example_name.old.editor.system.logic.GoToStartOfTimeLine
import io.github.some_example_name.old.editor.system.logic.PrevTickButtonTap
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.systems.simulation.ControllerKeys
import io.github.some_example_name.old.editor.system.logic.NextTickButtonTap
import io.github.some_example_name.old.editor.system.logic.PanScreen
import io.github.some_example_name.old.editor.system.logic.SaveGenome
import io.github.some_example_name.old.editor.system.logic.TapScreen
import io.github.some_example_name.old.editor.system.logic.TimeSlider
import io.github.some_example_name.old.editor.system.logic.ZoomCamera
import io.github.some_example_name.old.editor.tutorial.TutorialTask.Actions
import io.github.some_example_name.old.editor.tutorial.TutorialTask.Edits
import io.github.some_example_name.old.editor.tutorial.TutorialTask.Organism
import io.github.some_example_name.old.editor.undo_redo_commands.AddNeuralLinkCommand
import io.github.some_example_name.old.editor.undo_redo_commands.CancelMutationCommand
import io.github.some_example_name.old.editor.undo_redo_commands.ChangeDivideCommand
import io.github.some_example_name.old.editor.undo_redo_commands.DivideCellCommand
import io.github.some_example_name.old.editor.undo_redo_commands.MoveCellCommand
import io.github.some_example_name.old.editor.undo_redo_commands.MutateCellCommand
import io.github.some_example_name.old.editor.undo_redo_commands.RemoveCellCommand
import io.github.some_example_name.old.editor.undo_redo_commands.UndoRedoCommand
import io.github.some_example_name.old.systems.genomics.genome.Action

/**
 * Обучение редактору генома: от камеры и первого деления до «Франкенштейна» — организма,
 * который плывёт по клавише (Controller -> Tail), изгибается мышцами в противофазе (нейрон y = -x)
 * и моргает хамелеоном от часов (нейрон y = t -> нейрон с cos). Каждую часть игрок сразу испытывает
 * в мире. Задания проверяют состав, а не форму; насколько тело похоже на готовую рыбку из начала,
 * показывает последний шаг (TutorialLikeness).
 *
 * Как сделать каждое действие на ПК и телефоне, пишут тексты шагов в I18NBundle
 * (`tutorial.<id>.text`); задания проверяют команды (см. EditorTutorial).
 */
object TutorialSteps {

    const val LEAF = "leaf"
    const val FAT = "fat"
    const val CONTROLLER = "controller"
    const val TAIL = "tail"
    const val MUSCLE = "muscle"
    const val CHAMELEON = "chameleon"
    const val TIME = "time"
    const val COS = "cos"
    const val SIN = "sin"
    const val LINEAR = "linear"

    /** Цвет нейросвязи по умолчанию (DIGenomeEditorContainer.linkColor при запуске). */
    private val DEFAULT_LINK_COLOR: Color = Color.CYAN

    // ------------------------------------------------------------ проверки организма

    /**
     * Нейроны с косинусом, до которых доходит сигнал нейрона-часов (y = t) — напрямую или
     * через другие клетки.
     */
    private fun clockedCosines(s: OrganismSnapshot): List<Int> {
        val fromClock = s.reachableFrom(s.neurons(TIME))
        return s.neurons(COS).filter { fromClock[it] }
    }

    /** Куда доходит качание косинуса: клетки после нейронов с cos, у которых c != 0. */
    private fun swing(s: OrganismSnapshot): BooleanArray =
        s.reachableFrom(clockedCosines(s).filter { s.c[it] != 0f })

    private val hasController = Organism("has_controller") { it.count(CONTROLLER) >= 1 }
    private val hasTail = Organism("has_tail") { it.count(TAIL) >= 1 }
    private val controllerToTail = Organism("controller_to_tail") { it.reaches(CONTROLLER, TAIL) }
    private val clockNeuron = Organism("clock_neuron") { it.neurons(TIME).isNotEmpty() }
    private val cosNeuron = Organism("cos_neuron") { clockedCosines(it).isNotEmpty() }
    // Амплитуда проверяется у любого нейрона с cos, а не только подключённого к часам:
    // игрок ставит c в диалоге раньше, чем проводит связь, и должен сразу видеть, что попал.
    private val cosAmplitude = Organism("cos_amplitude") { s -> s.neurons(COS).any { s.c[it] != 0f } }
    // Отдельным пунктом (автор, 06.12.2026): сначала сами мышцы, потом проводка к ним.
    private val twoMuscles = Organism("two_muscles") { it.count(MUSCLE) >= 2 }
    private val muscles = Organism("muscles") { it.count(MUSCLE, swing(it)) >= 2 }
    private val hasChameleon = Organism("has_chameleon") { it.count(CHAMELEON) >= 1 }
    private val chameleon = Organism("chameleon") { it.count(CHAMELEON, swing(it)) >= 1 }

    /** Нейрон-«минус»: y = ax + b с a < 0 переворачивает сигнал (на шаге противофазы a = -1, y = -x). */
    private fun isNegator(s: OrganismSnapshot, cell: Int) =
        s.cellTypes[cell] == NEURON && s.formulas[cell] == LINEAR && s.a[cell] < 0f

    private val negNeuron = Organism("neg_neuron") { s ->
        val reached = swing(s)
        s.cellTypes.indices.any { reached[it] && isNegator(s, it) }
    }

    /**
     * Противофаза: одна мышца получает качание cos как есть, другая — только перевёрнутым. Мышца, к которой приходит и
     * то и другое, не считается: входы складываются и гасят друг друга.
     */
    private val antiphase = Organism("antiphase") { s ->
        val sign = s.polarityFrom(clockedCosines(s).filter { s.c[it] != 0f }) { isNegator(s, it) }
        var plus = 0
        var minus = 0
        for (i in 0 until s.size) if (s.cellTypes[i] == MUSCLE) when (sign[i]) {
            OrganismSnapshot.PLUS -> plus++
            OrganismSnapshot.MINUS -> minus++
        }
        plus >= 1 && minus >= 1
    }

    // ------------------------------------------------------------ проверки правок

    private fun isDivide(command: UndoRedoCommand, cellType: String? = null) =
        command is DivideCellCommand && (cellType == null || command.divide.cellType == cellType)

    /**
     * Правка сделана повтором последнего действия: правый клик на ПК, касание с включённой кнопкой повтора на телефоне
     * (решено в TapScreen при касании).
     */
    private fun isRepeat(cause: UiEditorCommands?) = cause is TapScreen && !cause.isLeft && !cause.isCtrl

    /** Мутация в Fat клетки, которая не Fat. */
    private fun isFatMutation(command: UndoRedoCommand) =
        command is MutateCellCommand && command.action.cellType == FAT && command.clickedCell.actual?.cellType != FAT

    /** Новая связь, а не снятие старой: снятие — тот же AddNeuralLinkCommand с живой связью. */
    private fun isNewLink(command: UndoRedoCommand) = command is AddNeuralLinkCommand && command.linkIndex == -1

    /** Делений повтором на шаге «Повтор действия». */
    const val REPEAT_DIVISIONS = 10

    /** Связей новым цветом на шаге «Цвет и удаление связи». */
    const val COLOR_LINKS = 3

    /**
     * В теле не осталось нейросвязей. На шаге «Цвет и удаление связи» это и новые цветные, и цепочка шага «Нейросвязи»:
     * других связей у учебного организма нет — их открывает тот же шаг (автор, 07.12.2026: «удалить и нейролинки из 21
     * шага»). Проверка по взрослому телу, как у всех заданий организма: что потом поплывёт в мире.
     */
    private val noLinks = Organism("remove_all_links") { it.linkCount == 0 }

    /** Правка, которая ставит клетке цвет не тот, что у её типа (или был до мутации). */
    private fun changesColor(command: UndoRedoCommand): Boolean = when (command) {
        is DivideCellCommand -> isOwnColor(command.divide)
        is ChangeDivideCommand -> isOwnColor(command.divide)
        is MutateCellCommand -> command.action.color.let { it != null && it != command.clickedCell.actual?.color }
        else -> false
    }

    private fun isOwnColor(action: Action): Boolean {
        val color = action.color ?: return false
        val type = action.cellType ?: return false
        val cells = DIGenomeEditorContainer.cellList
        return cells.containsKey(type) && cells.byKey(type).defaultColor != color
    }

    // ------------------------------------------------------------ шаги

    private val KEY_W = ControllerKeys.indexOf("W")

    private val atEnd get() = DIGenomeEditorContainer.currentTick == DIGenomeEditorContainer.lastTick
    private val atStart get() = DIGenomeEditorContainer.currentTick == 0

    /** Касание пустого места мира левой кнопкой (или пальцем с инструментом «организм»): там садится организм. */
    private fun isSpawn(command: GameCommand) =
        command is SimulationIntent.TapWorld && command.tap.isLeftButton && (command.tap.target?.index ?: -1) < 0

    /**
     * Удержание W: 2 секунды при 30 тиках в секунду (SimulationData.targetUPS по умолчанию). Автор 06.12.2026: «пусть
     * подержит хотя бы 2-3 секунды» — рыбка за это время заметно проплывает. Тики, а не секунды часов: так считает и
     * повтор .bug.
     */
    const val HOLD_W_TICKS = 60

    private fun holdW() = TutorialTask.Hold(
        "hold_w", HOLD_W_TICKS,
        press = { it is SimulationIntent.SetControllerKey && it.pressed && it.index == KEY_W },
        release = { it is SimulationIntent.SetControllerKey && !it.pressed && it.index == KEY_W },
    )

    /** Приблизить камеру мира к организму — посмотреть, как он двигается (после посадки). */
    private fun zoomIn() = Actions("zoom_in", 1, afterOthers = true) { it is SimulationIntent.ZoomCamera }

    /**
     * Испытание в мире: шаг редактора, с которого «Сохранить и протестировать» уводит в мир (TutorialSession), и шаг мира
     * с заданиями [tasks]. «Далее» нет ни там, ни там: в мир ведёт кнопка сохранения, назад — «Меню» → «Назад в
     * редактор» (GoTutorialContinue), уже с испытанным геномом. Сохранять можно только на шаге испытания: с другого шага
     * «Сохранить и протестировать» увело бы организм в мир без обучения ([afterTest]).
     */
    private fun test(id: String, vararg tasks: TutorialTask) = arrayOf(
        TutorialStep("test_$id", unlocks = setOf(TutorialSkill.SAVE)),
        TutorialStep("world_$id", tasks.toList(), place = TutorialPlace.WORLD),
    )

    /** Умения, которые закрывает шаг редактора сразу после испытания в мире (см. [test]). */
    private val afterTest = setOf(TutorialSkill.SAVE)

    val all: List<TutorialStep> = listOf(
        TutorialStep("welcome"),

        // ГОТОВАЯ РЫБКА (автор, 06.12.2026): сначала показать, что получится, научить шкале времени и испытанию в мире
        // на ней, а потом собирать своё из зиготы. Шаги короткие: в каждом мало текста и одно-два действия.
        // Сразу взрослая рыбка, а не зигота: «вот что получится».
        TutorialStep("ready", genome = TutorialGenome.FISH, stage = TutorialStage.LAST),

        // С первой стадии: ползунок ведёт рост от зиготы до взрослой рыбки.
        TutorialStep(
            "slider", stage = TutorialStage.FIRST, tasks = listOf(
                Actions("slider_end", 1) { it is TimeSlider && atEnd },
                Actions("slider_start", 1, afterOthers = true) { it is TimeSlider && atStart },
            ),
            unlocks = setOf(TutorialSkill.TIMELINE)
        ),

        // Этот и следующий шаг — тоже с первой стадии (автор, 06.12.2026): игрок мог после заданий снова увести ползунок в
        // конец, и тогда «>» сразу упирался бы в последнюю стадию.
        TutorialStep(
            "stage_buttons", listOf(
                Actions("next_to_end", 1) { it is NextTickButtonTap && atEnd },
                Actions("prev_to_start", 1, afterOthers = true) { it is PrevTickButtonTap && atStart },
            ),
            stage = TutorialStage.FIRST
        ),

        TutorialStep(
            "end_buttons", listOf(
                Actions("jump_end", 1) { it is GoToEndOfTimeLine },
                Actions("jump_start", 1, afterOthers = true) { it is GoToStartOfTimeLine },
            ),
            stage = TutorialStage.FIRST
        ),

        // «Далее» нет: в мир уводит «Сохранить и протестировать» (TutorialSession).
        TutorialStep("save_test", unlocks = setOf(TutorialSkill.SAVE), stage = TutorialStage.LAST),

        TutorialStep("world_spawn", listOf(Actions("spawn_one", 1, match = ::isSpawn)), place = TutorialPlace.WORLD),

        TutorialStep("world_keys", listOf(holdW()), place = TutorialPlace.WORLD),

        TutorialStep("world_more", listOf(Actions("spawn_more", 3, match = ::isSpawn)), place = TutorialPlace.WORLD),

        // «Далее» нет: в редактор возвращает «Меню» → «Назад в редактор» (GoTutorialContinue), уже с зиготой.
        TutorialStep("world_back", place = TutorialPlace.WORLD),

        TutorialStep(
            "camera", listOf(
                Actions("camera_pan", 1) { it is PanScreen && DIGenomeEditorContainer.isDruggingCamera },
                Actions("camera_zoom", 1) { it is ZoomCamera },
            ),
            unlocks = setOf(TutorialSkill.CAMERA),
            // Сохранять снова можно только на испытаниях: иначе «Сохранить и протестировать» увело бы недоделанный организм в мир.
            locks = afterTest,
            // Дальше игрок собирает своё из одной клетки.
            genome = TutorialGenome.ZYGOTE
        ),

        // Время — раньше деления: на стадии 0 зигота уже делится (getEmptyGenome), и
        // поделить там нечего, пока не перейдёшь на следующую. Шкалу игрок уже знает по рыбке — текст короткий.
        TutorialStep(
            "timeline", listOf(
                Actions("next_stage", 1) {
                    (it is NextTickButtonTap || it is GoToEndOfTimeLine || it is TimeSlider) &&
                        DIGenomeEditorContainer.currentTick > 0
                },
            )
        ),

        TutorialStep("first_divide", listOf(Edits("divide_any", 1) { c, _ -> isDivide(c) }), setOf(TutorialSkill.DIVIDE)),

        // Три, а не пять (автор, 03.12.2026): шаг ведёт подсветкой по накатанной, пять одинаковых делений — лишнее.
        TutorialStep("divide_leaf", listOf(Edits("divide_leaf", 3) { c, _ -> isDivide(c, LEAF) })),

        TutorialStep(
            "repeat", listOf(
                // Правый клик (на телефоне — нажатие в режиме «повторить») повторяет прошлую правку — здесь деление листа.
                // Десять делений, и только делений (автор, 06.12.2026: «слишком много удалений и слишком мало клеток»):
                // дальше клетки удаляют, и к нейросвязям тело оставалось почти пустым. Было пять любых повторов (03.12).
                Edits("repeat_divide", REPEAT_DIVISIONS) { c, cause -> isDivide(c) && isRepeat(cause) }
            ),
            unlocks = setOf(TutorialSkill.REPEAT)
        ),

        // Текст шага рассказывает и о кнопке «Симметрия».
        TutorialStep("move", listOf(Edits("move_cell", 1) { c, _ -> c is MoveCellCommand }), setOf(TutorialSkill.MOVE, TutorialSkill.SYMMETRY)),

        // Пять отмен и пять возвратов (автор, 06.12.2026), и на это время — ничего другого: новая правка очистила бы стек
        // возврата. Камера и время стек не трогают — их можно.
        TutorialStep(
            "undo", listOf(
                TutorialTask.History("undo", 5, redo = false),
                TutorialTask.History("redo", 5, redo = true, afterOthers = true),
            ),
            unlocks = setOf(TutorialSkill.UNDO),
            only = setOf(TutorialSkill.UNDO, TutorialSkill.CAMERA, TutorialSkill.TIMELINE)
        ),

        // Сначала одна мутация через окно, потом ещё через последнее действие (автор, 06.12.2026): так видно, зачем повтор,
        // и что для окна клетки повтор надо выключать.
        TutorialStep(
            "mutate", listOf(
                Edits("mutate_leaf_fat", 1) { c, cause ->
                    isFatMutation(c) && (c as MutateCellCommand).clickedCell.actual?.cellType == LEAF && !isRepeat(cause)
                },
                Edits("repeat_fat", 2) { c, cause -> isFatMutation(c) && isRepeat(cause) },
                // Мутация видна на следующей стадии: туда и ведёт шаг (автор, 03.12.2026).
                seeResult(),
            ),
            unlocks = setOf(TutorialSkill.MUTATE)
        ),

        TutorialStep(
            "color", listOf(
                Edits("cell_color", 1) { c, cause -> changesColor(c) && !isRepeat(cause) },
                Edits("repeat_color", 2) { c, cause -> changesColor(c) && isRepeat(cause) },
                seeResult(),
            ),
            setOf(TutorialSkill.CELL_COLOR)
        ),

        // Отмена мутации — первой: удаление веток могло бы снести клетки со всеми мутациями, и отменять было бы нечего.
        TutorialStep(
            "remove", listOf(
                Edits("cancel_mutation", 1) { c, _ -> c is CancelMutationCommand },
                Edits("remove_cell", 1) { c, cause -> c is RemoveCellCommand && !isRepeat(cause) },
                Edits("repeat_remove", 2) { c, cause -> c is RemoveCellCommand && isRepeat(cause) },
                // Удаление и отмена делаются на ранних стадиях; итог виден в конце (автор, 03.12.2026).
                Actions("go_to_end", 1, afterOthers = true) {
                    it is GoToEndOfTimeLine || DIGenomeEditorContainer.currentTick == DIGenomeEditorContainer.lastTick
                },
            ),
            unlocks = setOf(TutorialSkill.CHANGE_REMOVE)
        ),

        TutorialStep(
            "neural_links", listOf(
                Edits("neural_link", 3) { c, _ -> isNewLink(c) },
                // Цепочка, а не три отдельные связи: так видно, что сигнал идёт по клеткам дальше.
                Organism("link_chain") { it.hasChain(3) },
            ),
            unlocks = setOf(TutorialSkill.NEURAL_LINKS)
        ),

        // Несколько связей новым цветом, потом снять все связи тела — и новые, и цепочку прошлого шага (автор, 06–07.12.2026):
        // снимать связи нужно уметь не хуже, чем проводить, а лишние связи потом мешали бы собирать своё.
        TutorialStep(
            "link_color", listOf(
                Edits("link_color", COLOR_LINKS) { c, _ -> isNewLink(c) && (c as AddNeuralLinkCommand).color != DEFAULT_LINK_COLOR },
                noLinks,
            ),
            unlocks = setOf(TutorialSkill.LINK_COLOR)
        ),

        // Здесь же — задание со звёздочкой: повторить рыбку из начала (сходство — на последнем шаге, TutorialLikeness).
        TutorialStep("signals"),

        TutorialStep("controller", listOf(hasController, hasTail, controllerToTail)),

        // Каждую часть — сразу в мир, посмотреть, как работает (автор, 06.12.2026).
        *test("controller", Actions("spawn_own", 1, match = ::isSpawn), holdW()),

        TutorialStep("clock", listOf(clockNeuron, cosNeuron, cosAmplitude), locks = afterTest),

        TutorialStep("muscles", listOf(twoMuscles, muscles)),

        *test("muscles", Actions("spawn_own", 1, match = ::isSpawn), zoomIn()),

        // Противофаза (автор, 06.12.2026): вторая мышца получает cos через нейрон y = -x — одна сжимается, другая
        // расслабляется, и тело изгибается, а не дышит целиком.
        TutorialStep("antiphase", listOf(negNeuron, antiphase), locks = afterTest),

        *test("antiphase", Actions("spawn_own", 1, match = ::isSpawn), zoomIn()),

        TutorialStep("chameleon", listOf(hasChameleon, chameleon), locks = afterTest),

        // Всё вместе: пока игрок доделывал остальное, что-то могло отвалиться.
        TutorialStep(
            "frankenstein", listOf(
                controllerToTail, cosNeuron, cosAmplitude, antiphase, chameleon,
                Actions("save", 1) { it is SaveGenome },
            ),
            unlocks = setOf(TutorialSkill.SAVE)
        ),

        TutorialStep("finish"),
    )

    /**
     * «Посмотри результат»: переход на следующую стадию после остальных заданий шага — правка генома видна на ней.
     * Засчитывается только когда остальное уже сделано (TutorialTask.Actions.afterOthers).
     */
    private fun seeResult() = Actions("see_result", 1, afterOthers = true) {
        it is NextTickButtonTap || it is GoToEndOfTimeLine || it is TimeSlider
    }

    const val ZYGOTE = "zygote"
    const val NEURON = "neuron"

    /** Клетки в списке типов обучения (автор, 03.12.2026: только нужные — проще найти). */
    val CELL_TYPES: Set<String> = setOf(LEAF, FAT, CONTROLLER, TAIL, NEURON, MUSCLE, CHAMELEON)

    /**
     * Формулы в списке обучения (автор, 06.12.2026: остальные отключить): y = ax + b (у новой клетки по умолчанию, ею же
     * переворачивают сигнал), часы, cos игрока и sin готовой рыбки — её нейроны игрок может открыть.
     */
    val FORMULAS: Set<String> = setOf(LINEAR, TIME, COS, SIN)
}
