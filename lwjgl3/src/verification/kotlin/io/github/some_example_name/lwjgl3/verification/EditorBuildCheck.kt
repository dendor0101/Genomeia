package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import io.github.some_example_name.lwjgl3.DesktopFileProvider
import io.github.some_example_name.old.commands.GoGenomeEditor
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.editor.geometry.CellPlacement
import io.github.some_example_name.old.editor.system.BodyOverlaps
import io.github.some_example_name.old.editor.system.command.BodyRelinker
import io.github.some_example_name.old.editor.system.logic.*
import io.github.some_example_name.old.game.MyGame
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import io.github.some_example_name.old.systems.genomics.genome.encodeGenome
import io.github.some_example_name.old.systems.genomics.genome.decodeGenome
import io.github.some_example_name.old.core.utils.PortableRandom
import java.io.File
import kotlin.system.exitProcess

/**
 * Сборка геномов в настоящем редакторе — те же команды, что шлёт игрок (касание клетки → деление с местом из
 * таблицы мест, перетаскивание, отмена и повтор), — и проверка пересчёта связей после правки (EditorBodyRelinker).
 *
 * На каждый сид два организма:
 *  - «обычный»: делятся только клетки последней стадии, как растят тело по порядку. Тот же список команд второй раз
 *    без пересчёта (relinker = null — как было до него) обязан дать ТОТ ЖЕ геном: обычное деление пересчёт не трогает.
 *  - «с правками»: ещё деления на ранних стадиях, перенос клеток, отмена и повтор. Здесь у сдвинутых клеток не
 *    должно остаться перекрытий без связи; для сравнения — сколько их остаётся у тех же команд без пересчёта.
 * Каждый собранный геном сохраняется (.genome, как кнопкой «Сохранить»), читается обратно и сравнивается.
 *
 * Запуск: gradlew :lwjgl3:editorBuildCheck [-Pseeds=6] [-Pactions=70]. Геномы и снимки — в lwjgl3/build/editor-build-check.
 */
fun main() {
    io.github.some_example_name.lwjgl3.DesktopPlatform.install()
    val out = File(System.getProperty("check.out", "lwjgl3/build/editor-build-check")).apply { deleteRecursively(); mkdirs() }
    val seeds = System.getProperty("check.seeds", "6").toInt()
    val actions = System.getProperty("check.actions", "70").toInt()
    val config = Lwjgl3ApplicationConfiguration().apply {
        setPreferencesConfig(java.nio.file.Files.createTempDirectory("genomeia-editor-build-").toString(), com.badlogic.gdx.Files.FileType.Absolute)
        setTitle("Genomeia — сборка геномов в редакторе")
        setWindowedMode(900, 900)
        useVsync(false)
        setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3)
        disableAudio(true)
    }
    val check = EditorBuildCheck(MyGame(DesktopFileProvider()), out, seeds, actions)
    Lwjgl3Application(check, config)
    exitProcess(if (check.failed) 1 else 0)
}

private val WORLD_TICKS = System.getProperty("check.worldTicks", "3000").toInt()

private val TYPES =listOf("leaf", "fat", "bone", "muscle", "sucker", "producer", "neuron", "tail", "eye")

private class EditorBuildCheck(
    private val game: MyGame,
    private val out: File,
    private val seeds: Int,
    private val actions: Int
) : ApplicationListener by game {

    var failed = false
    private var frame = 0
    private val jobs = ArrayDeque<Job>()
    private var job: Job? = null
    private val report = StringBuilder()

    /** Одна сборка: сид, «с правками» ли, с пересчётом ли; записанные команды — для повтора без пересчёта. */
    private class Job(val seed: Int, val edits: Boolean, val relink: Boolean, val replay: List<UiEditorCommands>?) {
        val sent = ArrayList<UiEditorCommands>()
        var stages: List<GenomeStage> = emptyList()
        var cells = 0
        var lastTick = 0
        var unlinked = 0
        var added = 0
        var divides = 0
        var moves = 0
        var undos = 0
        var redos = 0
        /** Касания, после которых делить было нельзя: какое окно открылось вместо деления. */
        val skipped = sortedMapOf<String, Int>()
    }

    private val results = HashMap<Triple<Int, Boolean, Boolean>, Job>()

    /** Сохранённые геномы — испытать в мире (кнопка «Испытать» редактора: GoSimulation с именем генома). */
    private val worldQueue = ArrayDeque<String>()
    private var worldName: String? = null
    private var worldStart = -1
    private val worldStats = LinkedHashMap<String, String>()
    @Volatile private var worldDone: String? = null

    override fun create() {
        // Свои геномы — во временной папке, а не в genomes/ рабочей копии.
        io.github.some_example_name.old.core.GameFiles.dataRoot = Gdx.files.absolute(File(out, "data").absolutePath)
        game.create()
        for (seed in 1..seeds) for (edits in listOf(false, true)) {
            jobs += Job(seed, edits, relink = true, replay = null)
            jobs += Job(seed, edits, relink = false, replay = emptyList()) // команды подставятся после первой
        }
    }

    override fun render() {
        try {
            game.render()
            frame++
            val current = job
            if (current == null) {
                if (frame < 6) return
                val next = jobs.removeFirstOrNull() ?: return worldStep()
                job = next
                frame = 0
                DIGameGlobalContainer.navigationCommandsManager.performCommand(GoGenomeEditor(null))
                return
            }
            when (frame) {
                8 -> build(current)
                12 -> {
                    capture(current)
                    results[Triple(current.seed, current.edits, current.relink)] = current
                    // Как игрок: из редактора — в меню, оттуда новый геном.
                    DIGameGlobalContainer.navigationCommandsManager.performCommand(io.github.some_example_name.old.commands.GoMenu)
                    job = null
                    frame = 0
                }
            }
        } catch (e: Throwable) {
            failed = true
            report.appendLine("ПАДЕНИЕ: ${e.stackTraceToString()}")
            finish()
        }
    }

    /**
     * Испытание в мире: геном растёт WORLD_TICKS тиков на наибольшей скорости, затем по физике мира — живых клеток,
     * живых связей и на сколько кусков (из двух клеток и больше) распалось тело. Считается в потоке симуляции после
     * тика (completedTickObserver), как в MapRun.
     */
    private fun worldStep() {
        val name = worldName
        if (name == null) {
            if (worldQueue.isEmpty()) return finish()
            // Новый мир — только при стоящем потоке прежнего (SimulationViewModel.startWorld).
            if (io.github.some_example_name.old.core.DISimulationContainer.simulationSystem.isThreadRunning) return
            val next = worldQueue.removeFirst()
            // Испытываются все с пересчётом и «с правками» без него — для сравнения.
            if (next.endsWith("-old") && next.contains("-plain-")) return
            worldName = next; println("[check] мир: $next, дальше $worldQueue")
            worldStart = -1
            worldDone = null
            frame = 0
            DIGameGlobalContainer.navigationCommandsManager.performCommand(
                io.github.some_example_name.old.commands.GoSimulation(world = null, genomeName = next)
            )
            return
        }
        if (game.screen !is io.github.some_example_name.old.features.simulation.SimulationScreen) return
        val c = io.github.some_example_name.old.core.DISimulationContainer
        val sim = c.simulationData
        if (worldStart < 0) {
            worldStart = sim.tickCounter; println("[check] мир открыт на тике $worldStart")
            c.simulationSystem.completedTickObserver = {
                if (worldDone == null && sim.tickCounter - worldStart >= WORLD_TICKS) worldDone = worldSummary()
            }
            // Организм сажает касание игрока по миру — в центр.
            c.userCommandManager.push(
                io.github.some_example_name.old.commands.PlayerCommand.Tap(c.gridManager.gridWidth * 0.5f, c.gridManager.gridHeight * 0.5f)
            )
            sim.maxSpeed = true
            sim.isPlay = true
            return
        }
        val done = worldDone
        if (done == null) {
            check(frame < 60_000) { "$name: мир не дошёл до $WORLD_TICKS тиков" }
            return
        }
        sim.isPlay = false
        c.simulationSystem.completedTickObserver = null
        worldStats[name] = done; println("[check] $name: $done")
        // Как выход из испытания: экран мира заменяется и закрывается вместе с потоком. GoMenu оставил бы его в стеке.
        DIGameGlobalContainer.navigationCommandsManager.performCommand(
            io.github.some_example_name.old.commands.GoReplace(io.github.some_example_name.old.commands.GoMenu)
        )
        worldName = null
        frame = 0
    }

    private fun worldSummary(): String {
        val s = io.github.some_example_name.old.core.DISimulationContainer.worldPhysics.bridge.world.state
        val n = s.n
        val parent = IntArray(n) { it }
        fun find(i: Int): Int { var r = i; while (parent[r] != r) r = parent[r]; var v = i; while (parent[v] != r) { val nx = parent[v]; parent[v] = r; v = nx }; return r }
        var links = 0
        for (k in 0 until s.conCount) {
            if (s.conDead[k]) continue
            val a = s.conA[k]; val b = s.conB[k]
            if (s.cellDead[a] || s.cellDead[b]) continue
            links++
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[maxOf(ra, rb)] = minOf(ra, rb)
        }
        val size = IntArray(n)
        var cells = 0
        for (i in 0 until n) if (!s.cellDead[i] && s.restInvMass[i] != 0f) { cells++; size[find(i)]++ }
        val pieces = size.filter { it >= 2 }.sortedDescending()
        return "$cells\t$links\t${pieces.size}\t${pieces.take(4)}"
    }

    private fun send(job: Job, command: UiEditorCommands) {
        job.sent += command
        DIGenomeEditorContainer.editorLogicSystem.putUiCommand(command)
        // Окна действия экран показал бы — здесь их не ждём: команда деления уже собрана сама.
        DIGenomeEditorContainer.uiScreenCommands = null
    }

    private fun build(job: Job) {
        val ed = DIGenomeEditorContainer
        val manager = ed.commandEditorStackManager
        // Новый геном — зигота с одним делением (getEmptyGenome).
        check(ed.editorSimulationSystem.genomeStageInstruction.sumOf { it.cellActions.size } == 1) {
            "редактор открылся не с новым геномом: действий " + ed.editorSimulationSystem.genomeStageInstruction.map { it.cellActions.size }
        }
        // История правок у контейнера редактора общая на все заходы — так задумано: после испытания в мире игрок
        // отменяет правки того же генома. На другом геноме старая отмена ничего не делает (UndoRedoCommand.undo
        // сверяет геном), но случайные «отменить» проверки попадали бы в неё впустую — сборка начинается с чистой.
        ed.commandEditorStackManager.clear()
        val real = manager.relinker
        if (!job.relink) manager.relinker = null
        else if (real != null) manager.relinker = object : BodyRelinker by real {
            override fun missingLinks(before: io.github.some_example_name.old.editor.system.BodyLayout) =
                real.missingLinks(before).also { m -> job.added += m.values.sumOf { it.size } }
        }
        try {
            val replay = if (job.relink) null else results.getValue(Triple(job.seed, job.edits, true)).sent
            if (replay != null) replay.forEach { send(job, it) } else randomBuild(job)
        } finally {
            manager.relinker = real
        }
        // Итог: последний тик выращенного тела.
        send(job, GoToEndOfTimeLine)
        job.stages = ed.editorSimulationSystem.genomeStageInstruction.toList()
        job.lastTick = ed.lastTick
        val relinker = real ?: error("редактор без пересчёта связей")
        val layout = relinker.snapshot()
        job.cells = layout.size
        val lists = HashMap<Int, Set<Int>>()
        for (stage in job.stages) for (a in stage.cellActions.values) a.divide?.let { lists[it.id] = it.physicalLink.keys }
        job.unlinked = BodyOverlaps.missingLinks(layout, BooleanArray(layout.size) { true }, lists).values.sumOf { it.size }
        val divides = job.stages.sumOf { s -> s.cellActions.values.count { it.divide != null } }
        check(job.cells == divides + 1) { "клеток ${job.cells}, а делений $divides" }

        // Сохранение — как кнопкой «Сохранить» (EditorLogicSystem.saveCurrentGenome), и чтение обратно.
        val name = "check-${job.seed}-${if (job.edits) "edits" else "plain"}-${if (job.relink) "relink" else "old"}"
        val genome = ed.genomeBaker.bakeGrown(name)
        val bytes = encodeGenome(genome)
        File(out, "$name.genome").writeBytes(bytes)
        io.github.some_example_name.old.systems.genomics.genome.saveGenome(genome, name)
        worldQueue += name
        val back = decodeGenome(bytes)
        check(back.genomeStageInstruction == job.stages) { "$name: прочитанный геном не совпал с собранным" }
    }

    private fun randomBuild(job: Job) {
        val ed = DIGenomeEditorContainer
        val rnd = PortableRandom(job.seed * 1000L + if (job.edits) 1 else 0)
        repeat(actions) {
            val roll = rnd.nextInt(100)
            when {
                job.edits && roll < 10 && ed.commandEditorStackManager.undoStack.isNotEmpty() -> {
                    send(job, CtrlZ); job.undos++
                    if (rnd.nextInt(2) == 0) { send(job, CtrlY); job.redos++ }
                }
                job.edits && roll < 22 -> if (move(job, rnd)) job.moves++
                else -> if (divide(job, rnd)) job.divides++
            }
        }
    }

    /**
     * Тик деления. Кадр последнего тика открывает новую стадию, кадр перед ним — последняя стадия: «обычная» сборка
     * растит тело по порядку — дописывает последнюю стадию и иногда открывает новую. «С правками» в трети случаев
     * делит на ранней стадии.
     */
    private fun pickTick(job: Job, rnd: PortableRandom) {
        val last = DIGenomeEditorContainer.lastTick
        val tick = when {
            job.edits && last > 1 && rnd.nextInt(3) == 0 -> rnd.nextInt(last)
            last == 0 || rnd.nextInt(4) == 0 -> last
            else -> last - 1
        }
        send(job, TimeSlider(tick))
    }

    private fun cellsNow(): IntArray {
        val ed = DIGenomeEditorContainer
        val list = ArrayList<Int>()
        ed.cellReplay.forEachInTick(ed.currentTick) { _, index, _, _, _, _ -> list += index }
        return list.toIntArray()
    }

    private fun divide(job: Job, rnd: PortableRandom): Boolean {
        val ed = DIGenomeEditorContainer
        pickTick(job, rnd)
        val cells = cellsNow()
        if (cells.isEmpty()) return false
        // Касание клетки — логика сама ищет места под каждый радиус (как у игрока). Клетка, которая на этой стадии
        // уже делится или которой тесно, открывает только мутацию: как игрок, пробуем другую, до шести раз.
        var dialog: ShowMutateOrDivideDialog? = null
        for (attempt in 0 until 6) {
            val index = cells[rnd.nextInt(cells.size)]
            val x = ed.particleEntity.x(index); val y = ed.particleEntity.y(index)
            job.sent += TapScreen(x, y, isLeft = true, isCtrl = false)
            ed.editorLogicSystem.putUiCommand(TapScreen(x, y, isLeft = true, isCtrl = false))
            val shown = ed.uiScreenCommands
            ed.uiScreenCommands = null
            dialog = shown as? ShowMutateOrDivideDialog
            if (dialog != null) break
            val key = shown?.javaClass?.simpleName ?: "мимо"
            job.skipped[key] = (job.skipped[key] ?: 0) + 1
        }
        if (dialog == null) return false
        send(job, DivideDialog(dialog.clickedCell, dialog.newDividedCellPosition, dialog.places))
        val maxR = dialog.places.maxRadius ?: return false
        val steps = CellPlacement.childRadiusStep(maxR)
        val radius = CellPlacement.childRadius(if (steps > 0) rnd.nextInt(steps + 1) else 0)
        val position = dialog.places.positionFor(radius) ?: return false
        val action = Action(cellType = TYPES[rnd.nextInt(TYPES.size)], radius = radius)
        send(job, TryToDivide(dialog.clickedCell.index, position, action))
        return true
    }

    /**
     * Перетаскивание дочери на 0.1–0.6 в случайную сторону. Тащить можно только «призрака» — клетку, которая родится
     * делением этой стадии (CellSearchManager.getClickedCellIndex); на ранней стадии с ней сдвигаются и её потомки.
     */
    private fun move(job: Job, rnd: PortableRandom): Boolean {
        val ed = DIGenomeEditorContainer
        val last = ed.lastTick
        if (last < 1) return false
        send(job, TimeSlider(rnd.nextInt(last)))
        val now = HashSet<Int>()
        ed.cellReplay.forEachInTick(ed.currentTick) { _, _, id, _, _, _ -> now += id }
        val ghosts = ArrayList<Int>()
        ed.cellReplay.forEachInTick(ed.currentTick + 1) { _, index, id, _, _, _ -> if (id !in now) ghosts += index }
        if (ghosts.isEmpty()) return false
        val index = ghosts[rnd.nextInt(ghosts.size)]
        val x = ed.particleEntity.x(index); val y = ed.particleEntity.y(index)
        send(job, TouchDown(x, y))
        if (ed.grabbedCellIndex == -1) { send(job, FlingScreen); return false }
        val angle = rnd.nextFloat() * 6.2831855f
        val len = 0.1f + rnd.nextFloat() * 0.5f
        val dx = StrictMath.cos(angle.toDouble()).toFloat() * len
        val dy = StrictMath.sin(angle.toDouble()).toFloat() * len
        send(job, PanScreen(x + dx, y + dy, dx, dy))
        send(job, FlingScreen)
        return true
    }

    private fun capture(job: Job) {
        val pix = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
        val name = "check-${job.seed}-${if (job.edits) "edits" else "plain"}-${if (job.relink) "relink" else "old"}"
        PixmapIO.writePNG(Gdx.files.absolute(File(out, "$name.png").absolutePath), pix, -1, true)
        pix.dispose()
    }

    private fun finish() {
        if (report.isEmpty() || !report.startsWith("ПАДЕНИЕ")) {
            report.appendLine("сид\tсборка\tклеток\tстадий\tделений\tпереносов\tотмен\tповторов\tдописано связей\tперекрытий без связи: с пересчётом / без\tгеном без пересчёта")
            for (seed in 1..seeds) for (edits in listOf(false, true)) {
                val a = results[Triple(seed, edits, true)] ?: continue
                val b = results[Triple(seed, edits, false)] ?: continue
                val same = a.stages == b.stages
                val verdict = when {
                    !edits && !same -> { failed = true; "ОТЛИЧАЕТСЯ — пересчёт тронул обычное деление" }
                    !edits && a.added != 0 -> { failed = true; "пересчёт дописал ${a.added} при обычном делении" }
                    edits && a.unlinked > 0 && a.unlinked >= b.unlinked -> { failed = true; "перекрытия без связи не убавились" }
                    same -> "тот же"
                    else -> "другой (ожидаемо: правки)"
                }
                report.appendLine("$seed\t${if (edits) "с правками" else "обычная"}\t${a.cells}\t${a.lastTick}\t${a.divides}\t${a.moves}\t${a.undos}\t${a.redos}\t${a.added}\t${a.unlinked} / ${b.unlinked}\t$verdict\t${a.skipped}")
            }
        }
        if (worldStats.isNotEmpty()) {
            report.appendLine()
            report.appendLine("в мире через $WORLD_TICKS тиков\tживых клеток\tживых связей\tкусков\tкрупнейшие куски")
            worldStats.forEach { (name, line) -> report.appendLine("$name\t$line") }
        }
        report.appendLine(if (failed) "ИТОГ: ЕСТЬ ОШИБКИ" else "ИТОГ: всё сошлось")
        File(out, "report.tsv").writeText(report.toString())
        println(report)
        Gdx.app.exit()
    }
}
