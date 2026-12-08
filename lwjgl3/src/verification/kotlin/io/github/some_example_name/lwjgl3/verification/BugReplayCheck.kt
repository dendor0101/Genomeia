package io.github.some_example_name.lwjgl3.verification

import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.Gdx
import io.github.some_example_name.old.systems.simulation.SimulationSystem
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.graphics.Color
import io.github.some_example_name.lwjgl3.DesktopFileProvider
import io.github.some_example_name.old.bug.BugFile
import io.github.some_example_name.old.bug.BugImage
import io.github.some_example_name.old.bug.BugKind
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.bug.BugReports
import io.github.some_example_name.old.bug.ReplayTarget
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.commands.GoGenomeEditor
import io.github.some_example_name.old.commands.GoMenu
import io.github.some_example_name.old.commands.GoReplace
import io.github.some_example_name.old.commands.GoSimulation
import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.commands.ScreenCell
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.core.GameFiles
import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.editor.system.Axial
import io.github.some_example_name.old.editor.system.logic.GoToEndOfTimeLine
import io.github.some_example_name.old.editor.system.logic.NextTickButtonTap
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinkColor
import io.github.some_example_name.old.editor.system.logic.SetSymmetry
import io.github.some_example_name.old.entities.SubstancesEntity
import io.github.some_example_name.old.features.genomes.GenomesIntent
import io.github.some_example_name.old.features.genomes.GenomesScreen
import io.github.some_example_name.old.features.genomes.GenomesTab
import io.github.some_example_name.old.features.menu.MenuIntent
import io.github.some_example_name.old.features.levels.editor.LevelInfo
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.features.worldeditor.WorldEdit
import io.github.some_example_name.old.features.worldeditor.WorldEditorIntent
import io.github.some_example_name.old.features.worldeditor.WorldSpec
import io.github.some_example_name.old.cells.ControllerData
import io.github.some_example_name.old.journal.JournalFormat
import io.github.some_example_name.old.journal.SessionJournal
import io.github.some_example_name.old.game.MyGame
import io.github.some_example_name.old.systems.genomics.genome.Action
import io.github.some_example_name.old.systems.genomics.genome.CellAction
import io.github.some_example_name.old.systems.genomics.genome.Genome
import io.github.some_example_name.old.systems.genomics.genome.GenomeStage
import io.github.some_example_name.old.systems.genomics.genome.LinkData
import io.github.some_example_name.old.systems.genomics.genome.encodeGenome
import io.github.some_example_name.old.systems.genomics.library.GenomeCatalog
import io.github.some_example_name.old.systems.maps.MapSave
import io.github.some_example_name.old.systems.rules.CellRule
import io.github.some_example_name.old.systems.rules.WorldRule
import io.github.some_example_name.render.DebugFilter
import io.github.some_example_name.render.RenderMode
import java.io.File
import kotlin.system.exitProcess

/**
 * Сквозная проверка записи и повтора бага: настоящая игра в окне, два запуска.
 *
 *  record — игра проходит сценарий ТОЛЬКО через обработчики команд, как игрок: импорт
 *           старого JSON-генома перетаскиванием в окно, меню, редактор генома, редактор
 *           мира, мир с организмами (импортированный — первым), клавиши контроллера,
 *           сохранение мира, рестарт. В конце — отчёт кнопкой-жуком (без окна).
 *  replay — новый процесс проигрывает этот .bug и сверяет: все команды применены,
 *           контрольные суммы журнала сошлись, хэши состояния мира совпали.
 *
 * Запуск: gradlew :lwjgl3:bugReplayCheck (record выполняется сам, перед ним).
 * Мир стартует уровнем с lua — gradlew :lwjgl3:bugReplayCheck -Plevel.
 * Ненулевой код — регрессия: повтор разошёлся с записью.
 */
fun main(args: Array<String>) {
    // Потоки и возможности JVM — как у лаунчера: без них мир считался бы в одном потоке.
    io.github.some_example_name.lwjgl3.DesktopPlatform.install()
    val phase = args.firstOrNull() ?: "record"
    val pathFile = File(System.getProperty("bugReplayCheck.dir", "lwjgl3/build/bugReplayCheck"), "last-bug.txt")

    // Число воркеров симуляции. С одним порядок обработки чанков фиксирован — так проверяется
    // сам повтор, отдельно от недетерминизма параллельных фаз (см. итог проверки).
    System.getProperty("bugReplayCheck.workers")?.toIntOrNull()?.let { PlatformTuning.performanceCoreCount = it }

    // До создания игры: BugSession читает это свойство в самом начале create().
    val listener: (MyGame) -> ApplicationListener
    when (phase) {
        "record" -> {
            System.setProperty("genomeia.replay", "off")
            // Остаток прошлого прогона: попал бы в снимок папки геномов при запуске, и повтор
            // прошёл бы, даже не восстановив импорт из .bug.
            File("${GameFiles.GENOMES}/$IMPORT_NAME.genome").delete()
            File("${GameFiles.GENOMES}/$CONTROLLER_NAME.genome").delete()
            File("${GameFiles.GENOMES}/$PRODUCER_NAME.genome").delete()
            listener = { game -> Recorder(game, pathFile) }
        }
        "replay" -> {
            val bug = pathFile.readText().trim()
            println("Повтор: $bug")
            System.setProperty("genomeia.replay", bug)
            listener = { game -> Replayer(game, File(bug)) }
        }
        else -> error("фаза $phase: record или replay")
    }

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle("Genomeia — проверка повтора бага ($phase)")
        setWindowedMode(900, 700)
        setInitialVisible(false)
        // Проверка сохранения настроек не должна читать или менять профиль игрока.
        setPreferencesConfig(File(pathFile.parentFile,"preferences-$phase").absolutePath,com.badlogic.gdx.Files.FileType.Absolute)
        useVsync(false)
        setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3)
    }
    // -PrecordGpu=1 / -PreplayGpu=1 (genomeia.gpuPhysics=1): физика мира на карте CUDA — мимо настроек игрока, как у
    // разработчика при повторе .bug; =0 — только процессор. Повтор без ключа считает тем же, чем запись (журнал
    // PhysicsDeviceUsed, 30.11): с вариантом Б событий посреди тика биты мира на карте и на процессоре другие. Поэтому в фазе
    // повтора карта ставится всегда, если она есть (как у игры на ПК), а ключ =0 — проверка «запись на карте → повтор на
    // процессоре»: пометка в итоге и расхождение на первом тике с событием (с 30.11 и по-старому, -Dcuda.eventsB=0: широкая
    // фаза карты после событий перестраивается целиком, у Kotlin — по месту).
    val forced = System.getProperty("genomeia.gpuPhysics")
    val gpu = forced == "1" || (phase == "replay" && forced == null)
    if (gpu) println("Физика мира на карте: " + if (io.github.some_example_name.lwjgl3.DesktopPhysics.installNow()) "можно" else "карты нет — процессор")
    Lwjgl3Application(listener(MyGame(DesktopFileProvider())), config)
    if (gpu) println("Устройство тика ($phase): " + (io.github.some_example_name.old.core.PhysicsDevice.last?.report() ?: "не заводилось"))
    exitProcess(exitCode)
}

private var exitCode = 1

/** Старый JSON, который сценарий перетаскивает в окно, и имя, под которым он импортируется. */
private const val IMPORT_SOURCE = "core/src/test/resources/legacy-genomes/Leech.json"
private const val IMPORT_NAME = "bugReplayCheck-import"

/**
 * Геном с клетками Controller — его перетаскивают вместе с JSON. Своих данных клеток
 * (SpecialModData) нет ни в одном встроенном геноме, а без них хэши не проверяли бы ни
 * деление со своими данными (ADD_CELL), ни мутацию в Controller и из него
 * (ADD/DELETE_SPECIAL_MOD_DATA), ни замену данных на месте. Клавиши W и SPACE сценарий
 * зажимает — контроллеры их слышат. Геном не запечён: импорт допечёт его сам.
 */
private const val CONTROLLER_NAME = "bugReplayCheck-controller"

/**
 * Геном с продюсером, который рожает потомка, пока зажата W: контроллер (W) ведёт
 * нейросвязью в продюсер, а сценарий держит W 120 тиков. Без него рождение нового
 * организма в мире (OrganismSpawner, SPAWN_ORGANISM) в хэшах не проверялось бы: продюсеры
 * встроенных геномов за время сценария не срабатывают. Окно клавиши ограничивает потомство:
 * потомки за 120 тиков не вырастают и сами не рожают.
 */
private const val PRODUCER_NAME = "bugReplayCheck-producer"

/** Геном, который на экране «Геномы» переименовывают и удаляют. */
private const val TEMPORARY_NAME = "bugReplayCheck-temporary"

private fun producerGenome(): Genome {
    val toZygote = mapOf(0 to LinkData(length = 0.6f))
    return Genome(
        version = 24,
        name = PRODUCER_NAME,
        stageInstruction = listOf(
            GenomeStage(mapOf(
                0 to CellAction(divide = Action(id = 1, angle = 1.57f, cellType = "leaf", physicalLink = toZygote, color = Color.GREEN))
            )),
            GenomeStage(mapOf(
                0 to CellAction(divide = Action(
                    id = 2, angle = 0f, cellType = "controller", physicalLink = toZygote, color = Color.PURPLE,
                    funActivation = "linear", a = 1f, b = 0f, c = 0f, isSum = true, special = ControllerData("W")
                ))
            )),
            GenomeStage(mapOf(
                0 to CellAction(divide = Action(
                    id = 3, angle = 3.14f, cellType = "producer", physicalLink = toZygote, color = Color.RED,
                    funActivation = "linear", a = 1f, b = 0f, c = 0f, isSum = true
                ))
            )),
            // Нейросвязь контроллер -> продюсер: сигнал идёт к клетке 3 (directedNeuronLink).
            GenomeStage(mapOf(
                3 to CellAction(mutate = Action(physicalLink = mapOf(2 to LinkData(isNeuronal = true, directedNeuronLink = 3))))
            ))
        )
    )
}

private fun controllerGenome(): Genome {
    val link = mapOf(0 to LinkData(length = 0.6f))
    return Genome(
        version = 24,
        name = CONTROLLER_NAME,
        stageInstruction = listOf(
            // Деление в Controller: данные (клавиша W) едут к применению вместе с ADD_CELL.
            GenomeStage(mapOf(
                0 to CellAction(divide = Action(
                    id = 1, angle = 0f, cellType = "controller", physicalLink = link, color = Color.PURPLE,
                    funActivation = "linear", a = 1f, b = 0f, c = 0f, isSum = true, special = ControllerData("W")
                ))
            )),
            // Контроллер меняет клавишу на месте: тот же тип данных, новый объект в своём слоте.
            GenomeStage(mapOf(
                0 to CellAction(divide = Action(id = 2, angle = 3.14f, cellType = "leaf", physicalLink = link, color = Color.GREEN)),
                1 to CellAction(mutate = Action(special = ControllerData("SPACE")))
            )),
            // Лист становится контроллером, контроллер — листом: слоты данных заводятся и
            // удаляются командами.
            GenomeStage(mapOf(
                2 to CellAction(mutate = Action(
                    cellType = "controller", funActivation = "spike", a = 0.5f, b = 0f, c = 0f, isSum = true,
                    special = ControllerData("D")
                )),
                1 to CellAction(mutate = Action(cellType = "leaf"))
            ))
        )
    )
}

/** Сценарий игрока. Каждый шаг — команда через экран (ReplayTarget) или навигацию. */
private class Recorder(private val game: MyGame, private val pathFile: File) : ApplicationListener by game {

    private val cellLabs = CellLabReplayScenario(File(pathFile.parentFile, "cell-labs"))
    private var frames = 0
    private var step = 0
    private var waitUntilFrame = 0
    private var waitUntilTick = -1
    private var importedMapSlot: String? = null
    private var savedSlot: String? = null
    private lateinit var previousSlot: String
    private lateinit var previousMap: ByteArray
    private lateinit var blockedTemp: File
    private var startedAt = System.nanoTime()

    // Сверка посадки (plantTaps): с какого тика сверять (-1 — нечего), сколько организмов было до
    // касаний, сколько касаний и чьих.
    private var plantCheckTick = -1
    private var plantBefore = 0
    private var plantExpected = 0
    private var plantWhere = ""

    // Ожидание новой сессии мира (untilNewSession): эпоха журнала до старта или рестарта мира, -1 — не ждём.
    private var waitSessionAfter = -1

    override fun render() {
        try {
            game.render()
            frames++
            if (plantCheckTick >= 0 && DISimulationContainer.simulationData.tickCounter >= plantCheckTick) checkPlanted()
            if (!cellLabs.update()) return
            if (frames < waitUntilFrame) return
            if (waitUntilTick >= 0 && DISimulationContainer.simulationData.tickCounter < waitUntilTick) {
                check(System.nanoTime() - startedAt < TIMEOUT_NS) { "сценарий завис на шаге $step" }
                return
            }
            if (waitSessionAfter >= 0 && !newSessionTicked(waitSessionAfter)) {
                check(System.nanoTime() - startedAt < TIMEOUT_NS) { "сценарий завис на шаге $step" }
                return
            }
            waitUntilTick = -1
            waitSessionAfter = -1
            advance()
        } catch (e: Throwable) {
            e.printStackTrace()
            exitCode = 1
            Gdx.app.exit()
        }
    }

    private fun advance() {
        val data = DISimulationContainer.simulationData
        val navigation = DIGameGlobalContainer.navigationCommandsManager
        when (step++) {
            // Старый JSON перетаскивают в окно меню — как игрок на ПК. Импорт переводит и
            // запекает его, в журнал идёт GenomeImported со снимком .genome: повтор обязан
            // взять геном оттуда (в снимке папки при запуске его нет — см. main).
            0 -> {
                val dropped = File(pathFile.parentFile, "$IMPORT_NAME.json")
                dropped.parentFile.mkdirs()
                File(IMPORT_SOURCE).copyTo(dropped, overwrite = true)
                val controllers = File(pathFile.parentFile, "$CONTROLLER_NAME.genome")
                controllers.writeBytes(encodeGenome(controllerGenome()))
                val producers = File(pathFile.parentFile, "$PRODUCER_NAME.genome")
                producers.writeBytes(encodeGenome(producerGenome()))
                // Ещё один — его на экране «Геномы» переименуют и удалят (шаг 1).
                val temporary = File(pathFile.parentFile, "$TEMPORARY_NAME.genome")
                temporary.writeBytes(encodeGenome(producerGenome().copy(name = TEMPORARY_NAME)))
                game.filesDropped(listOf(dropped.absolutePath, controllers.absolutePath, producers.absolutePath, temporary.absolutePath))
                check(IMPORT_NAME in GenomeCatalog.playerNames()) {
                    "перетащенный $IMPORT_SOURCE не появился среди геномов"
                }
                check(CONTROLLER_NAME in GenomeCatalog.playerNames()) { "геном с контроллерами не импортировался" }
                check(PRODUCER_NAME in GenomeCatalog.playerNames()) { "геном с продюсером не импортировался" }
                pause(10)
            }

            // Меню отдало перетащенные файлы экрану «Геномы» — он и открыт. Здесь же
            // переименование и удаление: повтор обязан проделать их с файлами песочницы.
            // Потом вкладка встроенных и редактор генома: первый встроенный геном (он читается
            // из ассетов, а не из папки), листаем стадии, симметрия, цвет связей.
            1 -> {
                check(DIGameGlobalContainer.game.screen is GenomesScreen) {
                    "после перетаскивания геномов открыт ${DIGameGlobalContainer.game.screen}, а не экран «Геномы»"
                }
                screen(GenomesIntent.Rename(TEMPORARY_NAME, "$TEMPORARY_NAME-renamed"))
                screen(GenomesIntent.Delete("$TEMPORARY_NAME-renamed"))
                check(GenomeCatalog.playerNames().none { it.startsWith(TEMPORARY_NAME) }) {
                    "переименованный и удалённый геном остался в папке"
                }
                screen(GenomesIntent.SelectTab(GenomesTab.BUNDLED))
                screen(GenomesIntent.OpenEditor(GenomeCatalog.bundledNames().first()))
                pause(5)
            }
            2 -> {
                repeat(3) { screen(NextTickButtonTap) }
                screen(SetSymmetry(Axial))
                screen(SetNeuralLinkColor(0x33cc99ff))
                screen(GoToEndOfTimeLine)
                navigation.performCommand(GoReplace(GoMenu))
                pause(5)
            }

            // Редактор мира: свой сид, кисть, пара мазков.
            3 -> {
                screen(MenuIntent.OpenWorldEditor("31415926"))
                pause(5)
            }
            4 -> {
                // Мир 256×256: на него рассчитаны точки посадки SPAWN.
                screen(WorldEditorIntent.SetWorldWidth(256))
                screen(WorldEditorIntent.SetWorldHeight(256))
                screen(WorldEditorIntent.SetDayNight(9))
                screen(WorldEditorIntent.SetBrushSize(4))
                screen(WorldEditorIntent.Paint(40, 40))
                screen(WorldEditorIntent.Paint(41, 41))
                screen(WorldEditorIntent.SetErasing(true))
                screen(WorldEditorIntent.Paint(90, 90))
                // Поляны под точками посадки: на рельефе касание организм не сажает (см. plantTaps).
                screen(WorldEditorIntent.SetBrushSize(SPAWN_CLEAR_BRUSH))
                for ((gx, gy) in SPAWN_CLEARINGS) screen(WorldEditorIntent.Paint(gx, gy))
                // Кнопка «Создать мир» — сама навигация, рецепт — то, что сейчас в редакторе.
                val world = WorldSpec(WorldSpec.mapCells(256), WorldSpec.mapCells(256), "31415926", 9, 0, listOf(
                    WorldEdit.Stroke(40, 40, 4, erase = false, circle = true),
                    WorldEdit.Stroke(41, 41, 4, erase = false, circle = true),
                    WorldEdit.Stroke(90, 90, 4, erase = true, circle = true),
                ) + SPAWN_CLEARINGS.map { (gx, gy) -> WorldEdit.Stroke(gx, gy, SPAWN_CLEAR_BRUSH, erase = true, circle = true) })
                // Касания шага 5 — только в начавшейся сессии мира (untilNewSession).
                untilNewSession()
                if (WITH_LEVEL) {
                    // Уровень едет в GoSimulation.level: lua, палитра и цель — в команде.
                    // Скрипт сеет еду, а еда входит в хэш мира, поэтому если повтор не
                    // восстановит уровень, сверка разойдётся не «когда-нибудь», а сразу.
                    navigation.performCommand(
                        GoSimulation(
                            world = null,
                            genomeName = null,
                            level = LevelInfo(
                                id = 1,
                                nameKey = "bugReplayCheck-level",
                                hasLua = true,
                                logic = LEVEL_SCRIPT,
                                allowedCells = emptyMap(),
                                cellsNeed = 0,
                                needDestination = false,
                                destination = -1f to -1f,
                                world = world
                            )
                        )
                    )
                } else {
                    navigation.performCommand(GoSimulation(world, null))
                }
                pause(5)
            }

            // Мир: максимальная скорость, организмы, клавиши, камера.
            5 -> {
                screen(SimulationIntent.SetMaxSpeed(true))
                screen(SimulationIntent.SetRenderMode(RenderMode.TISSUE_MAP))
                screen(SimulationIntent.SetRenderMode(RenderMode.DEBUG))
                // Фильтр отладки — тоже команда игрока: повтор обязан её подать.
                screen(SimulationIntent.SetDebugFilter(DebugFilter.ENERGY))
                screen(SimulationIntent.SetFillAreas(true))
                screen(SimulationIntent.SetGenomeColors(true))
                // По умолчанию нейросвязи видны: подаём выключение, чтобы команда что-то меняла.
                screen(SimulationIntent.SetShowNeuralLinks(false))
                screen(SimulationIntent.SetMicroscopeParameter("density",1.7f))
                screen(SimulationIntent.SetMicroscopeParameter("packedPsf",1f))
                screen(SimulationIntent.SetMicroscopeParameter("halfGeometry",1f))
                screen(SimulationIntent.SetMicroscopeParameter("cachePaused",1f))
                screen(SimulationIntent.SetMicroscopeParameter("boundedOptics",1f))
                screen(SimulationIntent.ResetMicroscopeSettings)
                check(DISimulationContainer.renderSystem.opticalSettings.density==io.github.some_example_name.render.microscope.MicroscopeSettings.gameDefaults().density)
                check(!DISimulationContainer.renderSystem.opticalSettings.packedPsf)
                val genomes = DISimulationContainer.genomeManager.genomes
                // Импортированный — первым: геномов в папке больше, чем мест посадки, а он
                // должен попасть в мир, чтобы хэши проверили, что повтор взял тот же геном.
                val imported = GenomeCatalog.all().indexOf(IMPORT_NAME)
                check(imported >= 0 && genomes[imported].cellsAmount > 0) { "импортированный JSON не в мире или не запечён" }
                val controllers = GenomeCatalog.all().indexOf(CONTROLLER_NAME)
                check(controllers >= 0 && genomes[controllers].cellsAmount > 0) { "геном с контроллерами не в мире или не запечён" }
                val producers = GenomeCatalog.all().indexOf(PRODUCER_NAME)
                check(producers >= 0 && genomes[producers].cellsAmount > 0) { "геном с продюсером не в мире или не запечён" }
                val generated = listOf(imported, controllers, producers)
                val baked = generated + genomes.indices.filter { it !in generated && genomes[it].cellsAmount > 0 }
                screen(SimulationIntent.SelectGenome(GenomeCatalog.all()[baked.first()]))
                // Все запечённые геномы по кругу: нейросвязи, феромоны, глаза — всё, что
                // есть в папке, должно попасть в мир и в хэш состояния.
                println("Запечённых геномов: ${baked.size} из ${genomes.size}")
                val spawnOnly = SPAWN_GENOME?.let { name ->
                    GenomeCatalog.all().indexOf(name).also { check(it >= 0) { "нет генома $name" } }
                }
                plantTaps(SPAWN, "шаг 5") { i -> spawnOnly ?: baked[i % baked.size] }
                if (KILL_EVERY > 0 || FLING_EVERY > 0 || SPAWN_EVERY > 0) {
                    DISimulationContainer.userCommandManager.push(PlayerCommand.SetStress(KILL_EVERY, FLING_EVERY, SPAWN_EVERY))
                }
                screen(SimulationIntent.ZoomCamera(0.05f, 90f, 90f))
                untilTick(data.tickCounter + GROW_TICKS)
            }
            6 -> {
                if (WITH_LEVEL) {
                    // Уровень не только записан в журнале, но и реально работает: tick() скрипта
                    // считает тики в progress. Сколько еды дожило — зависит от рельефа и
                    // физики (частица в стене гибнет), поэтому мерило запуска — счётчик.
                    val ticks = DIGameGlobalContainer.luaEnv.env.rules.hud.progress
                    // Скрипт стартует с тика LEVEL_SCRIPT_START_TICK: тик 0 только строит мир.
                    val expected = GROW_TICKS - SimulationSystem.LEVEL_SCRIPT_START_TICK
                    check(ticks >= expected) { "уровень не запустился: tick() скрипта прошёл $ticks раз из $expected" }
                    val food = DISimulationContainer.entityList
                        .filterIsInstance<SubstancesEntity>().sumOf { it.aliveList.size }
                    println("Уровень: тиков скрипта $ticks, еды в мире $food")
                }
                // Выбор на паузе записывается сразу, команда мира — в первом тике после паузы.
                screen(SimulationIntent.SetPaused(true))
                val c = DISimulationContainer
                c.simulationSystem.betweenTicks {
                    val cells = c.cellEntity
                    if (cells.aliveList.size > 0) {
                        val index = cells.aliveList.getInt(0)
                        val target = ScreenCell(index, cells.getGeneration(index), SessionJournal.epoch)
                        screen(SimulationIntent.TapWorld(PlayerCommand.Tap(cells.getX(index), cells.getY(index), target = target)))
                    }
                }
                screen(SimulationIntent.SetPaused(false))
                screen(SimulationIntent.SetControllerKey(10, pressed = true))
                screen(SimulationIntent.SetControllerKey(14, pressed = true))
                untilTick(data.tickCounter + 120)
            }
            7 -> {
                screen(SimulationIntent.SetControllerKey(10, pressed = false))
                screen(SimulationIntent.SetControllerKey(14, pressed = false))
                // Перетаскивание частицы и вещество правой кнопкой.
                DISimulationContainer.userCommandManager.push(PlayerCommand.TouchDown(60f, 60f, true))
                DISimulationContainer.userCommandManager.push(PlayerCommand.Drag(61f, 61f, 1f, 1f))
                DISimulationContainer.userCommandManager.push(PlayerCommand.StopDrag)
                DISimulationContainer.userCommandManager.push(PlayerCommand.Tap(120f, 120f, isLeftButton = false))
                // Настройки мира (окно «Настройки мира»): гравитация будит спящих и идёт внешней
                // силой по воркерам, остальное — среда физики и числа клеток. Дальше их несут
                // сохранение (шаг 11), рестарт (12) и загрузка (16, 17) — см. шаг 18.
                val rules = DISimulationContainer.worldRules
                for ((key, value) in WORLD_RULES) DISimulationContainer.userCommandManager.push(PlayerCommand.SetWorldRule(key, value))
                DISimulationContainer.userCommandManager.push(
                    PlayerCommand.SetWorldRule("light", rules.standard[WorldRule.LIGHT.ordinal] * 2f)
                )
                DISimulationContainer.userCommandManager.push(PlayerCommand.SetWorldRule("maxEnergy", LEAF_MAX_ENERGY, "leaf"))
                DISimulationContainer.userCommandManager.push(PlayerCommand.SetWorldRule("cellSoftness", 3f, "fat"))
                untilTick(data.tickCounter + 200)
            }

            // Стресс запускается явными командами проверки.
            8 -> {
                if (STRESS_TICKS > 0) {
                    DISimulationContainer.userCommandManager.push(PlayerCommand.SetStress(KILL_EVERY, 1, SPAWN_EVERY))
                    untilTick(data.tickCounter + STRESS_TICKS)
                }
            }
            9 -> {
                if (STRESS_TICKS > 0) {
                    DISimulationContainer.userCommandManager.push(PlayerCommand.SetStress(1, FLING_EVERY, SPAWN_EVERY))
                    untilTick(data.tickCounter + STRESS_TICKS)
                }
            }
            10 -> {
                if (STRESS_TICKS > 0) DISimulationContainer.userCommandManager.push(PlayerCommand.SetStress(KILL_EVERY, FLING_EVERY, SPAWN_EVERY))
                pause(2)
            }

            // Сохранение мира — повтор должен сделать его на том же тике.
            11 -> {
                // Что вообще есть в мире: части хэша без объектов ничего не проверяют.
                println("В мире: " + DISimulationContainer.entityList.joinToString { "${it::class.simpleName}=${it.aliveList.size}" })
                println("Геномы: " + DISimulationContainer.genomeManager.genomes.filter { it.cellsAmount > 0 }.joinToString { it.name })
                val slot = DISimulationContainer.mapSave.nextSlot()
                savedSlot = slot
                screen(SimulationIntent.SaveWorld(slot))
                untilTick(data.tickCounter + 240)
            }

            // Рестарт: новая сессия мира со своим сидом. Его делает поток симуляции на своём тике —
            // ждём рестарт, а не кадры (untilNewSession).
            12 -> {
                untilNewSession()
                screen(SimulationIntent.Restart)
            }
            13 -> {
                plantTaps(SPAWN.take(2).map { (x, y) -> (x + 5f) to (y + 5f) }, "шаг 13, после рестарта") { null }
                untilTick(data.tickCounter + GROW_TICKS)
            }

            // Слот со старым миром, который игра ещё не открывала и не записывала.
            // Каталог на месте временного файла вызывает настоящую ошибку записи только
            // при записи сеанса. В чистой песочнице та же операция могла бы пройти.
            14 -> {
                previousSlot = MapSave.uniqueSlot("bugReplayCheck-previous")
                previousMap = MapSave.mapFile(savedSlot!!).readBytes()
                MapSave.mapFile(previousSlot).writeBytes(previousMap, false)
                blockedTemp = File(GameFiles.mapsDir().file(), "$previousSlot.map.tmp")
                check(blockedTemp.mkdir())
                screen(SimulationIntent.SaveWorld(previousSlot))
                pause(8)
            }
            15 -> {
                check(blockedTemp.delete())
                check(MapSave.mapFile(previousSlot).readBytes().contentEquals(previousMap))
                navigation.performCommand(GoReplace(GoMenu))
                pause(3)
            }
            16 -> {
                screen(MenuIntent.OpenSavedWorld(previousSlot))
                screen(SimulationIntent.SetPaused(false))
                screen(SimulationIntent.SetMaxSpeed(true))
                untilTick(data.tickCounter + 240)
            }

            // Внешняя .map: мир под именем файла (оно занято — «имя (2)») и снимок во
            // вложении, затем продолжение мира. Проверяет именно путь лаунчера и команду
            // MapImported, а не только ZIP-кодек.
            17 -> {
                importedMapSlot = MapSave.uniqueSlot(savedSlot!!)
                game.openFiles(listOf(MapSave.mapFile(savedSlot!!).file().absolutePath))
                check(MapSave.mapFile(importedMapSlot!!).exists()) { "карта не импортирована" }
                screen(SimulationIntent.SetPaused(false))
                screen(SimulationIntent.SetMaxSpeed(true))
                untilTick(data.tickCounter + 240)
            }

            // Отчёт кнопкой-жуком (без окна) — и конец.
            18 -> {
                // Загруженный мир (шаг 17) живёт по своим настройкам, а не по стандарту.
                val rules = DISimulationContainer.worldRules
                for ((key, value) in WORLD_RULES) {
                    check(rules[WorldRule.byKey(key)!!] == value) { "после загрузки мира настройка $key = ${rules[WorldRule.byKey(key)!!]}, а не $value" }
                }
                val leaf = rules.cellKeys.indexOf("leaf")
                check(rules[CellRule.MAX_ENERGY, leaf] == LEAF_MAX_ENERGY) { "после загрузки мира запас энергии листа не тот" }
                val bug = BugReports.create(BugKind.REPORT, "bugReplayCheck: сквозная проверка")
                // Как в окне отчёта: игрок дописал пояснение и приложил картинку после
                // первой кнопки — перепаковка не должна задеть журнал (повтор это проверит).
                BugReports.rewrite(bug, "bugReplayCheck: перепаковано", listOf(BugImage("1-test.png", TEST_PNG)))
                val snapshot = BugFile.readEntry(bug.file(), "${BugFile.ATTACHMENTS}maps/$previousSlot.map")
                check(snapshot != null && snapshot.contentEquals(previousMap)) { "В отчёте потерян исходный мир" }
                val journal = checkNotNull(BugFile.readEntry(bug.file(), BugFile.JOURNAL))
                check(JournalFormat.read(journal.inputStream()).entries.any {
                    it.command == SimulationIntent.SaveWorldFailed(previousSlot)
                }) { "Не записан отказ перезаписи" }
                MapSave.mapFile(previousSlot).delete()
                pathFile.parentFile.mkdirs()
                pathFile.writeText(bug.file().absolutePath)
                println("Записан ${bug.file().absolutePath} (${bug.length() / 1024} КБ) на тике ${data.tickCounter}")
                savedSlot?.let { MapSave.mapFile(it).delete() }
                importedMapSlot?.let { MapSave.mapFile(it).delete() }
                // Импортированный геном уже в .bug (приложения сессии) — из папки разработчика долой.
                GameFiles.genomesDir().child("$IMPORT_NAME.genome").delete()
                GameFiles.genomesDir().child("$CONTROLLER_NAME.genome").delete()
                GameFiles.genomesDir().child("$PRODUCER_NAME.genome").delete()
                exitCode = 0
                Gdx.app.exit()
            }
        }
    }

    /** Команда текущему экрану — тем же путём, что нажатие. */
    private fun screen(command: GameCommand) {
        val target = DIGameGlobalContainer.game.screen as? ReplayTarget
            ?: error("экран ${DIGameGlobalContainer.game.screen} не принимает команды")
        check(target.replay(command)) { "экран ${target::class.simpleName} не принял ${command.name}" }
    }

    private fun pause(frameCount: Int) {
        waitUntilFrame = frames + frameCount
    }

    private fun untilTick(tick: Int) {
        waitUntilTick = tick
    }

    /**
     * Ждать, пока мир начнёт новую сессию и пройдёт в ней первый тик; вызывать до команды, которая её
     * начинает. Сессию начинает поток симуляции (старт мира — сразу при запуске потока, рестарт — на
     * ближайшем своём тике), и начало сессии очищает очередь команд игрока (UserCommandManager.startSession):
     * касание, поставленное раньше, молча пропадает. 27.11 так терялась посадка шага 13 при -PspawnGrid=4:
     * шаг 12 ждал рестарт десятью кадрами, а тик большого мира дольше. Эпоха журнала растёт в начале
     * сессии, ещё до очистки очереди, поэтому ждём и первый тик: счётчик тиков растёт в tick() под тем
     * же замком, что берёт betweenTicks.
     */
    private fun untilNewSession() {
        waitSessionAfter = SessionJournal.epoch
    }

    private fun newSessionTicked(epochBefore: Int): Boolean {
        val c = DISimulationContainer
        return c.simulationSystem.betweenTicks { SessionJournal.epoch != epochBefore && c.simulationData.tickCounter >= 1 }
    }

    /**
     * Посадка касаниями — со сверкой, что организмы сели. Касание по рельефу организм не сажает
     * (UserCommandManager.canSpawnAt), и сценарий, чьи точки легли на рельеф, тихо пустел: 27.11 после
     * запекания рельефа в неподвижный слой сетки (016b59ad) из шести организмов главного мира садился
     * один. До того первый тик мира сажал их прямо в толщу: рельеф попадал в сетку поиска только в
     * конце тика, после команд игрока. Отсюда поляны [SPAWN_CLEARINGS] и сверка через пару тиков после
     * касаний: организмов прибавилось не меньше, чем касаний (больше можно: продюсеры, -PspawnEvery).
     */
    private fun plantTaps(points: List<Pair<Float, Float>>, where: String, genomeIndex: (Int) -> Int?) {
        val c = DISimulationContainer
        plantBefore = c.simulationSystem.betweenTicks { c.organEntity.aliveList.size }
        points.forEachIndexed { i, (x, y) -> c.userCommandManager.push(PlayerCommand.Tap(x, y, genomeIndex = genomeIndex(i))) }
        plantExpected = points.size
        plantWhere = where
        // Касание применяется в первом тике после постановки в очередь; запас — на то, что кадр видит тик с опозданием.
        plantCheckTick = c.simulationData.tickCounter + 3
    }

    /** Сверка [plantTaps]. Под убийствами и бросками (-PkillEvery, -PflingEvery) организм вправе погибнуть раньше — не сверяем. */
    private fun checkPlanted() {
        plantCheckTick = -1
        if (KILL_EVERY > 0 || FLING_EVERY > 0) return
        val c = DISimulationContainer
        val planted = c.simulationSystem.betweenTicks { c.organEntity.aliveList.size } - plantBefore
        check(planted >= plantExpected) {
            "$plantWhere: касаниями посажено организмов $planted из $plantExpected — точка посадки на рельефе? (SPAWN, SPAWN_CLEARINGS)"
        }
        println("Посадка ($plantWhere): сели $planted из $plantExpected")
    }

    companion object {
        /** Настройки мира шага 7: множители среды физики (стандарт 1) и гравитация, клеток в с². */
        val WORLD_RULES = listOf(
            "gravity" to 6f, "viscosity" to 2f, "waterDrag" to 1.5f, "friction" to 0.5f, "softness" to 1.5f
        )
        const val LEAF_MAX_ENERGY = 8f

        /** Картинка 1×1 PNG для проверки перепаковки. */
        val TEST_PNG: ByteArray = java.util.Base64.getDecoder()
            .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")

        /**
         * Организмы стоят плотно: столкновения тел — то место, где порядок потоков мог бы
         * просочиться в мир. -PspawnGrid=N ставит их сеткой N×N.
         */
        val SPAWN: List<Pair<Float, Float>> = run {
            val n = System.getProperty("bugReplayCheck.spawnGrid")?.toIntOrNull() ?: 2
            val step = 150f / n
            List(n * n) { i -> (25f + step * (i % n) + step / 2) to (25f + step * (i / n) + step / 2) }
        }

        /**
         * Поляны под точками [SPAWN] — ячейки карты редактора, где кисть [SPAWN_CLEAR_BRUSH] стирает рельеф
         * (шаг 4). Карта мельче мира в полтора раза (WorldSpec.MAP_CELLS_PER_WORLD_CELL). Без полян точки
         * ложатся на рельеф сида 31415926, и касание организм не сажает (см. Recorder.plantTaps).
         */
        val SPAWN_CLEARINGS: List<Pair<Int, Int>> = SPAWN.map { (x, y) ->
            (x * WorldSpec.MAP_CELLS_PER_WORLD_CELL).toInt() to (y * WorldSpec.MAP_CELLS_PER_WORLD_CELL).toInt()
        }

        /**
         * Радиус поляны в ячейках карты: 18 — это 12 клеток мира. Внутри и точка шага 13 (сдвиг на 5, 5 —
         * в 7 клетках от центра), а соседние поляны не сливаются и при -PspawnGrid=4 (шаг сетки 37.5 клетки).
         */
        const val SPAWN_CLEAR_BRUSH = 18

        /** Сколько тиков разбрасывать клетки, затем убивать: -PstressTicks=300. */
        val STRESS_TICKS = System.getProperty("bugReplayCheck.stressTicks")?.toIntOrNull() ?: 0

        /** Сколько тиков мир растёт после посадки: -PgrowTicks=3000 — длинный прогон. */
        val GROW_TICKS = System.getProperty("bugReplayCheck.growTicks")?.toIntOrNull() ?: 300

        /**
         * Мир стартует уровнем (-Plevel): проверяет, что уровень едет в журнале
         * (GoSimulation.level) и повтор поднимает его вместе с lua.
         *
         * Скрипт кладёт еду раз в 20 тиков. Еда — часть мира и входит в хэш состояния,
         * поэтому потерянный уровень ловится сверкой хэшей, а не глазами: без него еды
         * не будет вовсе.
         */
        val WITH_LEVEL = System.getProperty("bugReplayCheck.level") != null

        /**
         * Еда — в стёртый кистью круг карты (мазок 90,90 → клетка мира 60,60) и по случайной
         * точке из random() уровня: и сид сессии, и команды скрипта входят в хэш мира.
         */
        val LEVEL_SCRIPT = """
            local t = 0
            function tick()
                t = t + 1
                progress(t, 0)
                if t % 20 == 0 then
                    spawnFood(60, 60, 0.3)
                    spawnFood(20 + random(200), 20 + math.random(200), 0.3)
                end
            end
        """.trimIndent()

        /**
         * Сажать во все точки один геном: -PspawnGenome=bundled/Megalodon. Для замеров на
         * крупных телах; без параметра — все запечённые по кругу.
         */
        val SPAWN_GENOME: String? = System.getProperty("bugReplayCheck.spawnGenome")

        /**
         * Стресс жизненного цикла на всё время роста (PlayerCommand.SetStress): раз во сколько
         * тиков убить случайную клетку, отбросить клетку, посадить организм случайного генома.
         * -PkillEvery=7 -PflingEvery=11 -PspawnEvery=40 — смерти и рождения вперемешку, на
         * них проверяются возврат и повторная выдача арен.
         */
        val KILL_EVERY = System.getProperty("bugReplayCheck.killEvery")?.toIntOrNull() ?: 0
        val FLING_EVERY = System.getProperty("bugReplayCheck.flingEvery")?.toIntOrNull() ?: 0
        val SPAWN_EVERY = System.getProperty("bugReplayCheck.spawnEvery")?.toIntOrNull() ?: 0

        val TIMEOUT_NS = timeoutNanos()
    }
}

/**
 * Сколько ждать сценарий или повтор: 300 с, а с тенью физики на Rust (`-PrustShadow`, docs/RUST_PORT.md) — сколько велит
 * `bugReplayCheck.timeoutSec`: тень сверяет отпечаток мира каждый тик, и тик на мире с рельефом медленнее в разы.
 */
private fun timeoutNanos(): Long =
    (System.getProperty("bugReplayCheck.timeoutSec")?.toLongOrNull() ?: 300L) * 1_000_000_000L

/** Повтор: ждём итог BugReplay и выходим с его кодом. */
private class Replayer(private val game: MyGame, private val bug: File) : ApplicationListener by game {
    private fun checkPreviousMap() {
        val journal = checkNotNull(BugFile.readEntry(bug, BugFile.JOURNAL))
        val failures = JournalFormat.read(journal.inputStream()).entries.mapNotNull { it.command as? SimulationIntent.SaveWorldFailed }
        for (failure in failures.filter { it.slot.startsWith("bugReplayCheck-previous") }) {
            val original = checkNotNull(BugFile.readEntry(bug, "${BugFile.ATTACHMENTS}maps/${failure.slot}.map"))
            check(MapSave.mapFile(failure.slot).readBytes().contentEquals(original)) { "Повтор изменил прежнюю карту" }
            println("Прежняя карта в песочнице побайтно совпала с вложением (${original.size} байт)")
        }
    }


    private val startedAt = System.nanoTime()

    override fun render() {
        game.render()
        val result = BugReplay.result
        when {
            result != null -> {
                if (result) checkPreviousMap()
                println(if (result) "PASS: повтор совпал с записью" else "FAIL: повтор не дал ожидаемого — см. итог выше")
                exitCode = if (result) 0 else 1
                Gdx.app.exit()
            }
            System.nanoTime() - startedAt > TIMEOUT_NS -> {
                println("FAIL: повтор не закончился за ${TIMEOUT_NS / 1_000_000_000} с")
                exitCode = 1
                Gdx.app.exit()
            }
        }
    }

    private companion object {
        val TIMEOUT_NS = timeoutNanos()
    }
}
