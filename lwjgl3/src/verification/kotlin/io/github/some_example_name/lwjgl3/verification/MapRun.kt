package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import io.github.some_example_name.lwjgl3.DesktopFileProvider
import io.github.some_example_name.old.commands.GoSimulation
import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.core.GameFiles
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.features.simulation.SimulationScreen
import io.github.some_example_name.old.game.MyGame
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.RustEngine
import java.io.File
import java.io.PrintWriter
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Записанный мир (.map — например, из повтора с -PsaveAt, ReplaySaves.kt) без окна: открыть, прогнать [тиков] на
 * максимальной скорости и закрыть. Разбор бага с места перед ним, без повтора всего отчёта; данные игры — в своей
 * песочнице рядом с .map, у разработчика ничего не меняется.
 *
 *   gradlew --no-daemon :lwjgl3:mapRun -PmapFile=мир.map -Pticks=2000 [-Pworkers=1] [-PnoTail=1] [-Ppiece=клетка]
 *
 * -Ppiece — следить за куском клетки (номер из отметки игрока — номер клетки): частицы, связанные с ней живыми связями
 * мира физики, каждый тик — центр масс (связей), скорость центра масс (связей за тик) и спит ли он; строки — в
 * -PpieceOut (по умолчанию рядом с .map). -PnoTail=1 — хвосты не толкают: отладочные галочки в сохранение мира не входят.
 */
fun main(args: Array<String>) {
    val map = File(args.getOrNull(0) ?: error("укажите .map")).absoluteFile
    val ticks = args.getOrNull(1)?.toIntOrNull() ?: error("укажите число тиков")
    check(map.isFile) { "нет файла $map" }
    System.setProperty("genomeia.replay", "off")
    System.getProperty("mapRun.workers")?.toIntOrNull()?.let { PlatformTuning.performanceCoreCount = it }
    val root = File(map.parentFile, ".maprun-${map.nameWithoutExtension}")
    root.deleteRecursively()
    val slot = "maprun"
    File(root, GameFiles.MAPS).mkdirs()
    map.copyTo(File(File(root, GameFiles.MAPS), "$slot.map"), overwrite = true)
    for (dir in listOf(GameFiles.GENOMES, GameFiles.SETTINGS)) File(root, dir).mkdirs()
    val piece = System.getProperty("mapRun.piece")?.toIntOrNull()
    val pieceOut = File(System.getProperty("mapRun.pieceOut") ?: File(map.parentFile, "${map.nameWithoutExtension}-piece.tsv").path)

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle("Genomeia — мир ${map.name}")
        setWindowedMode(900, 700)
        setInitialVisible(false)
        setPreferencesConfig(File(root, "preferences").absolutePath, com.badlogic.gdx.Files.FileType.Absolute)
        useVsync(false)
        setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3)
    }
    Lwjgl3Application(MapRunner(MyGame(DesktopFileProvider()), root, slot, ticks,
        piece?.let { PieceTrack(it, pieceOut) }), config)
    exitProcess(mapRunExit)
}

private var mapRunExit = 1

private class MapRunner(private val game: MyGame, private val root: File, private val slot: String, private val ticks: Int,
                        private val piece: PieceTrack?) : ApplicationListener by game {
    private var startTick = -1

    override fun create() {
        GameFiles.dataRoot = Gdx.files.absolute(root.absolutePath)
        game.create()
        DIGameGlobalContainer.navigationCommandsManager.performCommand(GoSimulation(world = null, genomeName = null, savedWorld = slot))
    }

    override fun render() {
        game.render()
        if (game.screen !is SimulationScreen) return
        val sim = DISimulationContainer.simulationData
        if (startTick < 0) {
            startTick = sim.tickCounter
            println("Мир открыт: тик $startTick, движок физики ${RustEngine.name}")
            if (piece != null) DISimulationContainer.simulationSystem.completedTickObserver = { piece.onTick() }
            if (System.getProperty("mapRun.noTail") == "1") {
                DISimulationContainer.userCommandManager.push(PlayerCommand.SetPhysicsDebug(noTailThrust = true, noDeepKill = false))
                println("Хвосты выключены (SetPhysicsDebug noTail=true)")
            }
            sim.maxSpeed = true
            sim.isPlay = true
        }
        if (sim.tickCounter - startTick >= ticks) {
            sim.isPlay = false
            piece?.close()
            println("Прогон закончен: тик ${sim.tickCounter}")
            mapRunExit = 0
            Gdx.app.exit()
        }
    }
}

/**
 * Кусок клетки [cell] — только чтение, после тика (completedTickObserver): частицы мира физики, связанные с её частицей
 * живыми связями. Строка на тик: тик, частиц, масса, центр масс и его скорость в связях (за тик), спит ли организм,
 * дрожь — наибольшее и среднее по частицам куска ускорение относительно центра масс, связей за тик² (07.12.2026, отчёт
 * «почему так дёргается организм»: рывок мышц внутренний, центр масс его почти не видит). Тик, на котором сменилось
 * число частиц мира (рождение, гибель, уплотнение — номера могли сдвинуться), дрожь не меряет: 0.
 */
private class PieceTrack(private val cell: Int, out: File) {
    private val log = PrintWriter(out.bufferedWriter(), true).also {
        it.println("тик\tчастиц\tмасса\tцм_x\tцм_y\tv_x\tv_y\t|v|\tспит\tдрожь_макс\tдрожь_ср")
        println("Кусок клетки $cell → $out")
    }
    private var parent = IntArray(0)
    private var prevVx = FloatArray(0)
    private var prevVy = FloatArray(0)
    private var prevN = -1
    private var prevCvx = 0.0
    private var prevCvy = 0.0

    private fun find(i: Int): Int {
        var r = i
        while (parent[r] != r) r = parent[r]
        var v = i
        while (parent[v] != r) { val nx = parent[v]; parent[v] = r; v = nx }
        return r
    }

    fun onTick() {
        val tick = DISimulationContainer.simulationData.tickCounter
        val ce = DISimulationContainer.cellEntity
        val pe = DISimulationContainer.particleEntity
        val particle = if (cell < ce.isAlive.size && ce.isAlive[cell]) ce.particleIndexes[cell] else -1
        val s = DISimulationContainer.worldPhysics.bridge.world.state
        val p0 = if (particle >= 0) pe.physicsIndex[particle] else -1
        val n = s.n
        if (p0 < 0 || p0 >= n || s.cellDead[p0]) { log.println("$tick\tклетки нет"); return }
        if (parent.size < n) parent = IntArray(n)
        for (i in 0 until n) parent[i] = i
        for (c in 0 until s.conCount) {
            if (s.conDead[c]) continue
            val a = find(s.conA[c]); val b = find(s.conB[c])
            if (a != b) parent[maxOf(a, b)] = minOf(a, b)
        }
        val root = find(p0)
        var count = 0; var m = 0.0; var x = 0.0; var y = 0.0; var vx = 0.0; var vy = 0.0
        for (i in 0 until n) {
            if (s.cellDead[i] || find(i) != root || s.restInvMass[i] == 0.0f) continue
            val mi = 1.0 / s.restInvMass[i]
            count++; m += mi; x += mi * s.px[i]; y += mi * s.py[i]; vx += mi * s.vx[i]; vy += mi * s.vy[i]
        }
        val link = s.linkScale.toDouble()
        val toLinksPerTick = DT / link
        val cvx = vx / m * toLinksPerTick; val cvy = vy / m * toLinksPerTick
        val asleep = s.sleep.isAsleep(s.organismOf[p0])
        var shakeMax = 0.0; var shakeSum = 0.0
        if (n == prevN) {
            val acx = cvx - prevCvx; val acy = cvy - prevCvy
            for (i in 0 until n) {
                if (s.cellDead[i] || find(i) != root || s.restInvMass[i] == 0.0f) continue
                val a = Math.hypot((s.vx[i] - prevVx[i]) * toLinksPerTick - acx, (s.vy[i] - prevVy[i]) * toLinksPerTick - acy)
                shakeSum += a
                if (a > shakeMax) shakeMax = a
            }
        }
        if (prevVx.size < n) { prevVx = FloatArray(n); prevVy = FloatArray(n) }
        System.arraycopy(s.vx, 0, prevVx, 0, n); System.arraycopy(s.vy, 0, prevVy, 0, n)
        prevN = n; prevCvx = cvx; prevCvy = cvy
        log.println(String.format(Locale.ROOT, "%d\t%d\t%.3f\t%.4f\t%.4f\t%.5f\t%.5f\t%.5f\t%s\t%.5f\t%.5f",
            tick, count, m, x / m / link, y / m / link, cvx, cvy, Math.hypot(cvx, cvy), if (asleep) "да" else "нет",
            shakeMax, shakeSum / count))
    }

    fun close() = log.close()
}
