package io.github.some_example_name.old.editor.system.command

import io.github.some_example_name.old.editor.undo_redo_commands.UndoRedoCommand
import io.github.some_example_name.old.editor.undo_redo_commands.withDivideLinks
import io.github.some_example_name.old.editor.system.BodyLayout
import io.github.some_example_name.old.editor.system.logic.RestartSimulationCallBack
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import java.util.Stack

/**
 * Кто следит за правками генома: обучение считает по ним выполненные задания.
 *
 * Вызывается ПОСЛЕ того, как геном изменён и тело заново выращено, — слушатель может
 * смотреть на получившийся организм.
 */
interface EditorHistoryListener {
    /** Правка выполнена впервые или повторена (redo). */
    fun onApplied(command: UndoRedoCommand)

    /** Правка отменена (undo). */
    fun onUndone(command: UndoRedoCommand)
}

/**
 * «Перекрытие = связь» после правки (EditorBodyRelinker): правка может сдвинуть клетки — и своих потомков на поздних
 * тиках, — а списки связей у них посчитаны по прежней раскладке.
 */
interface BodyRelinker {
    /** Раскладка выращенного тела сейчас. */
    fun snapshot(): BodyLayout

    /** Геном, по которому выращено тело сейчас: раскладка, снятая при другом геноме, к нему не относится. */
    fun stages(): List<GenomeStage>

    /** Связи, которых не хватает сдвинутым с [before] клеткам (позже рождённая → (сосед → длина)); пусто — всё связано. */
    fun missingLinks(before: BodyLayout): Map<Int, Map<Int, Float>>
}

class CommandEditorStackManager() {
    val undoStack = Stack<UndoRedoCommand>()
    val redoStack = Stack<UndoRedoCommand>()
    private val MAX_COMMANDS = 32
    /** Проходов пересчёта связей на правку: каждый — перерастание тела; обычно хватает одного-двух. */
    private val MAX_RELINK_PASSES = 4
    lateinit var restartSimulationCallBack: RestartSimulationCallBack

    var historyListener: EditorHistoryListener? = null

    /** null — без пересчёта связей (тесты команд без выращенного тела). */
    var relinker: BodyRelinker? = null

    /**
     * Раскладка после прошлой правки/отмены/повтора и геном, при котором она снята. «До правки» берётся отсюда, а не
     * снимком в момент правки: перетаскивание (MoveCellCommand) двигает клетку на экране вживую, и снимок в момент
     * правки её уже видит на новом месте — сдвиг терялся (запись 79d2fb086fce, клетка 25). Геном сменили мимо истории
     * (открыли другой) — раскладка не его, тогда снимок в момент правки: иначе после открытия встроенного генома первая
     * же правка «сдвинула» бы всё тело и связала бы все его перекрытия.
     */
    private var settled: BodyLayout? = null
    private var settledFor: List<GenomeStage>? = null

    fun bind(restartSimulationCallBack: RestartSimulationCallBack) {
        this.restartSimulationCallBack = restartSimulationCallBack
    }

    fun executeCommand(command: UndoRedoCommand) {
        val relinker = relinker
        val before = relinker?.let { r -> settled.takeIf { settledFor == r.stages() } ?: r.snapshot() }
        command.redo()
        undoStack.push(command)
        if (undoStack.size > MAX_COMMANDS) {
            undoStack.removeElementAt(0)
        }
        redoStack.clear()
        restartSimulationCallBack.restartSimulation()
        // Связи для клеток, которые правка сдвинула (и для их потомков на поздних тиках), — частью той же правки.
        // Несколько проходов: тело редактора раскладывается и по связям, и новая связь сдвигает клетку дальше — она
        // встаёт внахлёст уже с другими. Сравнение — всегда с раскладкой до правки, так что сдвинутые на любом проходе
        // тоже проверяются.
        if (relinker != null && before != null) {
            for (pass in 0 until MAX_RELINK_PASSES) {
                val links = relinker.missingLinks(before)
                if (links.isEmpty()) break
                command.amend { stages -> stages.map { it.withDivideLinks(links) } }
                restartSimulationCallBack.restartSimulation()
            }
        }
        settle()
        historyListener?.onApplied(command)
    }

    fun undo() {
        if (!undoStack.isEmpty()) {
            val command = undoStack.pop()
            // Геном заменили мимо истории (открыли другой) — эта история к нему не относится.
            if (!command.undo()) {
                clear()
                return
            }
            redoStack.push(command)
            if (redoStack.size > MAX_COMMANDS) {
                redoStack.removeElementAt(0)
            }
            restartSimulationCallBack.restartSimulation()
            settle()
            historyListener?.onUndone(command)
        }
    }

    fun redo() {
        if (!redoStack.isEmpty()) {
            val command = redoStack.pop()
            if (!command.redo()) {
                clear()
                return
            }
            undoStack.push(command)
            if (undoStack.size > MAX_COMMANDS) {
                undoStack.removeElementAt(0)
            }
            restartSimulationCallBack.restartSimulation()
            settle()
            historyListener?.onApplied(command)
        }
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        settled = null
        settledFor = null
    }

    private fun settle() {
        val r = relinker ?: return
        settled = r.snapshot()
        settledFor = r.stages().toList()
    }
}
