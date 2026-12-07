package io.github.some_example_name.old.editor.tutorial

import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.editor.system.command.EditorHistoryListener
import io.github.some_example_name.old.editor.system.logic.CtrlY
import io.github.some_example_name.old.editor.system.logic.CtrlZ
import io.github.some_example_name.old.editor.system.logic.UiEditorCommands
import io.github.some_example_name.old.editor.undo_redo_commands.UndoRedoCommand

/**
 * Шаг обучения: экран текста и список заданий. Шаг пройден, когда выполнены все задания;
 * дальше игрок сам жмёт «Далее» (команда TutorialNextStep).
 *
 * Тексты — в I18NBundle по [id]: `tutorial.<id>.title`, `tutorial.<id>.text`.
 *
 * [unlocks] — умения, которые шаг показывает: с него они доступны (TutorialGate.kt). [locks] — умения, которые с
 * этого шага снова закрыты (так «Сохранить» нужно на испытании готовой рыбки, а потом — только в самом конце).
 *
 * [place] — где идёт шаг: в редакторе или в мире. Между ними переходят не «Далее», а сам игрок — кнопкой
 * «Сохранить и протестировать» и выходом «Назад в редактор» (EditorTutorial.enter).
 *
 * [genome] — что показать в редакторе, когда шаг начинается, [stage] — на какой стадии (EditorLogicSystem, по
 * команде TutorialNextStep).
 *
 * [only] — на этом шаге можно только это, а не всё открытое раньше. Так шаг отмены (автор, 06.12.2026): пока игрок
 * отменяет и возвращает правки, любая новая правка очистила бы стек возврата, и вернуть отменённое было бы нечем.
 */
class TutorialStep(
    val id: String,
    val tasks: List<TutorialTask> = emptyList(),
    val unlocks: Set<TutorialSkill> = emptySet(),
    val locks: Set<TutorialSkill> = emptySet(),
    val place: TutorialPlace = TutorialPlace.EDITOR,
    val genome: TutorialGenome? = null,
    val stage: TutorialStage? = null,
    val only: Set<TutorialSkill>? = null,
)

/** Стадия, с которой начинается шаг: первая или последняя (взрослый организм). */
enum class TutorialStage { FIRST, LAST }

/** Экран шага обучения. */
enum class TutorialPlace { EDITOR, WORLD }

/**
 * Геном, который шаг кладёт в редактор: готовая рыбка или новая зигота. Без него редактор, в который игрок вернулся из
 * мира, открывает тот геном, что испытывали (GoTutorialContinue): игрок собирает своё дальше.
 */
enum class TutorialGenome { FISH, ZYGOTE }

/**
 * Задание шага. Текст — `tutorial.task.<id>` (в нём {0} — сделано, {1} — нужно).
 *
 * Проверяются задания только по командам редактора, поэтому повтор .bug проходит
 * обучение ровно так же, как игрок: прогресс не хранится отдельно, а заново набирается
 * из тех же команд.
 */
sealed class TutorialTask(val id: String) {

    /** Сколько нужно сделать; у проверки организма — 1. */
    abstract val target: Int

    /**
     * Правки генома: команды истории редактора (деление, мутация, нейросвязь…). Отмена
     * правки (Ctrl+Z) снимает её и с задания, повтор (Ctrl+Y) — возвращает.
     *
     * [cause] — действие игрока, которым правка сделана: по нему отличается, например,
     * «повторить последнее действие» правым кликом от обычного деления через диалог.
     */
    class Edits(
        id: String,
        override val target: Int,
        val match: (command: UndoRedoCommand, cause: UiEditorCommands?) -> Boolean
    ) : TutorialTask(id)

    /**
     * Действия игрока, которые геном не меняют: камера, время, Ctrl+Z, сохранение, а в мире — посадка и клавиши
     * (команды SimulationIntent). [afterOthers] — считать только когда остальные задания шага уже выполнены
     * («посмотри результат правки», «и обратно»).
     */
    class Actions(
        id: String,
        override val target: Int,
        val afterOthers: Boolean = false,
        val match: (GameCommand) -> Boolean
    ) : TutorialTask(id)

    /**
     * Состав выращенного организма. Проверяется после каждой правки генома: что
     * сломали — задание снова не выполнено.
     */
    class Organism(
        id: String,
        val check: (OrganismSnapshot) -> Boolean
    ) : TutorialTask(id) {
        override val target get() = 1
    }

    /**
     * Отмена ([redo] = false) или возврат ([redo] = true) правок истории редактора. Считаются настоящие отмены — по
     * событиям истории, а не нажатия: нажатие на пустую историю ничего не отменяет. [afterOthers] — как у [Actions].
     *
     * Шаг с таким заданием пускает отмену и возврат по очереди (EditorTutorial.allowsHistory): сначала нужное число
     * отмен, потом столько же возвратов, — и стек правок после шага тот же, что до него.
     */
    class History(
        id: String,
        override val target: Int,
        val redo: Boolean,
        val afterOthers: Boolean = false
    ) : TutorialTask(id)

    /**
     * Удержание: от команды [press] до команды [release] прошло не меньше [ticks] тиков мира («зажми W на пару
     * секунд», автор 06.12.2026). Тики — по отметкам команд в журнале (SessionJournal.commandTick): повтор .bug
     * подаёт команду не раньше её тика, но с тем же номером в записи, и считает удержание так же, как у игрока.
     */
    class Hold(
        id: String,
        val ticks: Int,
        val press: (GameCommand) -> Boolean,
        val release: (GameCommand) -> Boolean
    ) : TutorialTask(id) {
        override val target get() = 1
    }
}

/**
 * Прохождение обучения в редакторе генома.
 *
 * Слушает два канала: команды игрока (EditorLogicSystem.putUiCommand — до и после
 * выполнения) и правки генома (история редактора, [EditorHistoryListener]). Правка всегда
 * случается внутри команды игрока, поэтому у неё есть причина — [cause].
 *
 * Шаг меняется только командой TutorialNextStep, а не сам: иначе шаг перелистнулся бы
 * посреди текста, который игрок ещё читает.
 */
class EditorTutorial(
    val steps: List<TutorialStep>,
    /** Организм редактора как он выращен сейчас. Зовётся только на шагах с проверкой организма. */
    private val readOrganism: () -> OrganismSnapshot
) : EditorHistoryListener {

    init {
        require(steps.isNotEmpty()) { "обучение без шагов" }
    }

    var stepIndex = 0
        private set

    /**
     * Умения, открытые шагами до [stepIndex] включительно (минус закрытые [TutorialStep.locks]); на последнем шаге —
     * все (TutorialGate.kt).
     */
    private val unlockedBy: List<Set<TutorialSkill>> = run {
        val open = HashSet<TutorialSkill>()
        steps.indices.map { i ->
            open += steps[i].unlocks
            open -= steps[i].locks
            if (i == steps.lastIndex) TutorialSkill.entries.toSet() else open.toSet()
        }
    }

    /** Умение уже показано (а шаг не ограничен своим [TutorialStep.only]): кнопки и действия его доступны. */
    fun allows(skill: TutorialSkill): Boolean = step.only?.contains(skill) ?: (skill in unlockedBy[stepIndex])

    /**
     * Команда требует ещё не показанного умения — редактор её не выполняет. Отмену и возврат шаг с заданием на них
     * пускает по очереди ([allowsHistory]).
     */
    fun blocks(command: UiEditorCommands, grabbingCell: Boolean): Boolean {
        if (command == CtrlZ && !allowsHistory(redo = false)) return true
        if (command == CtrlY && !allowsHistory(redo = true)) return true
        val skill = skillOf(command, grabbingCell) ?: return false
        return !allows(skill)
    }

    /**
     * Отмена ([redo] = false) или возврат сейчас нужны шагу. На шаге с заданием [TutorialTask.History] — только пока оно
     * не выполнено и только в свою очередь: лишняя отмена оставила бы правку в стеке возврата, ранний возврат сбил бы
     * счёт. На остальных шагах — как разрешает умение.
     */
    fun allowsHistory(redo: Boolean): Boolean {
        val tasks = step.tasks
        for (i in tasks.indices) {
            val task = tasks[i] as? TutorialTask.History ?: continue
            if (task.redo == redo) return !isDone(i) && (!task.afterOthers || othersDone(i))
        }
        return true
    }

    val step: TutorialStep get() = steps[stepIndex]

    val isLastStep: Boolean get() = stepIndex == steps.lastIndex

    /**
     * Есть кнопка «Далее» (или «Завершить» на последнем шаге). Её нет на шаге, за которым обучение идёт в другом
     * месте: туда игрок переходит сам, кнопкой экрана (TutorialStep.place).
     */
    val hasNextButton: Boolean get() = isLastStep || steps[stepIndex + 1].place == step.place

    /** Экран перерисовывает панель шага. */
    var onChanged: (() -> Unit)? = null

    private val maxTasks = steps.maxOf { it.tasks.size }

    /** Счётчики заданий [TutorialTask.Actions], [TutorialTask.History] и итог [TutorialTask.Hold] (0 или 1). */
    private val actions = IntArray(maxTasks)

    /** Тик нажатия, с которого идёт удержание [TutorialTask.Hold]; -1 — не нажато. */
    private val holdFrom = IntArray(maxTasks) { -1 }

    /** Правки, засчитанные заданиям [TutorialTask.Edits] на этом шаге. По ссылке: отмена снимает именно её. */
    private val edits = Array(maxTasks) { ArrayList<UndoRedoCommand>() }

    /** Итог проверок [TutorialTask.Organism]. */
    private val organism = BooleanArray(maxTasks)

    /** Геном менялся с последней проверки организма. */
    private var organismChanged = true

    private var cause: UiEditorCommands? = null

    init {
        checkOrganism()
    }

    /** Сколько сделано по заданию [task] шага (не больше нужного). */
    fun progress(task: Int): Int {
        val t = step.tasks[task]
        val done = when (t) {
            is TutorialTask.Edits -> edits[task].size
            is TutorialTask.Actions, is TutorialTask.History, is TutorialTask.Hold -> actions[task]
            is TutorialTask.Organism -> if (organism[task]) 1 else 0
        }
        return done.coerceAtMost(t.target)
    }

    fun isDone(task: Int): Boolean = progress(task) >= step.tasks[task].target

    /** Все задания шага, кроме [task], выполнены. */
    fun othersDone(task: Int): Boolean = step.tasks.indices.all { it == task || isDone(it) }

    val isStepDone: Boolean get() = step.tasks.indices.all(::isDone)

    fun beforeCommand(command: UiEditorCommands) {
        cause = command
    }

    /**
     * Команда игрока выполнена: в редакторе — UiEditorCommands, в мире — SimulationIntent. [tick] — тик мира, которым
     * команда помечена в журнале (SessionJournal.commandTick; -1 — мира нет): по нему меряется удержание.
     */
    fun afterCommand(command: GameCommand, tick: Int = -1) {
        cause = null
        step.tasks.forEachIndexed { i, task ->
            when (task) {
                is TutorialTask.Actions -> if (task.match(command) && (!task.afterOthers || othersDone(i))) actions[i]++
                is TutorialTask.Hold -> hold(i, task, command, tick)
                else -> {}
            }
        }
        checkOrganism()
        onChanged?.invoke()
    }

    /** Нажатие запоминает тик, отпускание засчитывает удержание не короче нужного. */
    private fun hold(i: Int, task: TutorialTask.Hold, command: GameCommand, tick: Int) {
        if (tick < 0) return
        if (task.press(command)) {
            if (holdFrom[i] < 0) holdFrom[i] = tick
        } else if (task.release(command) && holdFrom[i] >= 0) {
            if (tick - holdFrom[i] >= task.ticks) actions[i] = 1
            holdFrom[i] = -1
        }
    }

    override fun onApplied(command: UndoRedoCommand) {
        organismChanged = true
        val cause = cause
        step.tasks.forEachIndexed { i, task ->
            when (task) {
                is TutorialTask.Edits -> if (task.match(command, cause)) edits[i] += command
                // Возврат правки приходит сюда же, что и новая правка: отличает его причина — Ctrl+Y.
                is TutorialTask.History -> if (task.redo && cause == CtrlY && (!task.afterOthers || othersDone(i))) actions[i]++
                else -> {}
            }
        }
    }

    override fun onUndone(command: UndoRedoCommand) {
        organismChanged = true
        for (list in edits) list.removeAll { it === command }
        val cause = cause
        step.tasks.forEachIndexed { i, task ->
            if (task is TutorialTask.History && !task.redo && cause == CtrlZ && (!task.afterOthers || othersDone(i))) actions[i]++
        }
    }

    /**
     * Следующий шаг, если этот пройден. На последнем шаге ничего не делает: что делать
     * по его кнопке (выйти в меню), решает экран.
     */
    fun nextStep() {
        if (!isStepDone || !hasNextButton || isLastStep) return
        advance()
    }

    /**
     * Игрок пришёл в [place] (мир по «Сохранить и протестировать», редактор по «Назад в редактор»). Обучение идёт там
     * дальше — true, или его там нет — false (экран тогда открывается без обучения, а сеанс обучения закончен:
     * TutorialSession).
     *
     * В мир — только с последнего шага редактора перед шагами мира. В редактор — с любого шага мира: оставшиеся шаги
     * мира пропускаются (игрок мог вернуться раньше, чем дошёл до шага «вернись»).
     */
    fun enter(place: TutorialPlace): Boolean {
        if (step.place == place) return true
        if (place == TutorialPlace.WORLD) {
            if (isLastStep || steps[stepIndex + 1].place != place) return false
            advance()
            return true
        }
        while (step.place != place && !isLastStep) advance()
        return step.place == place
    }

    private fun advance() {
        stepIndex++
        actions.fill(0)
        holdFrom.fill(-1)
        edits.forEach { it.clear() }
        organism.fill(false)
        organismChanged = true
        checkOrganism()
    }

    private fun checkOrganism() {
        if (!organismChanged) return
        val tasks = step.tasks
        if (tasks.none { it is TutorialTask.Organism }) return
        organismChanged = false
        val snapshot = readOrganism()
        tasks.forEachIndexed { i, task ->
            if (task is TutorialTask.Organism) organism[i] = task.check(snapshot)
        }
    }
}
