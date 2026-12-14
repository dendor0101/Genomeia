package io.github.some_example_name.old.features.menu

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.math.MathUtils
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.cells.base.CellPalette
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.commands.GoExit
import io.github.some_example_name.old.commands.GoGenomeEditor
import io.github.some_example_name.old.commands.GoCampaign
import io.github.some_example_name.old.commands.GoGenomes
import io.github.some_example_name.old.commands.GoGuide
import io.github.some_example_name.old.editor.di.DIGenomeEditorContainer
import io.github.some_example_name.old.commands.GoSettings
import io.github.some_example_name.old.commands.GoSimulation
import io.github.some_example_name.old.commands.GoSupport
import io.github.some_example_name.old.commands.GoWorldEditor
import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.commands.UserCommandManager
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.core.DISingleThreadSimulationContainer
import io.github.some_example_name.old.core.GameFilePaths
import io.github.some_example_name.old.features.worldeditor.WorldEditorIntent
import io.github.some_example_name.old.features.worldeditor.WorldGenerator
import io.github.some_example_name.old.features.worldeditor.WorldSpec
import io.github.some_example_name.old.features.worldeditor.WorldTerrainManager
import io.github.some_example_name.old.journal.CommandSource
import io.github.some_example_name.old.journal.SessionAttachments
import io.github.some_example_name.old.journal.SessionJournal
import io.github.some_example_name.old.systems.genomics.library.GenomeCatalog
import io.github.some_example_name.old.systems.genomics.genome.GenomeManager
import io.github.some_example_name.old.systems.maps.MapNames
import io.github.some_example_name.old.systems.maps.MapSave
import io.github.some_example_name.old.systems.maps.SavedMap
import io.github.some_example_name.old.systems.render.RenderSystem
import io.github.some_example_name.old.systems.simulation.SingleThreadSimulationSystem
import kotlinx.serialization.Serializable
import kotlin.random.Random

/**
 * Что игрок хочет сделать в главном меню.
 *
 * Просмотр списков (миров, геномов) — не команда: это только окно с выбором, игру оно
 * не меняет. Команда — то, что выбрали.
 */
@Serializable
sealed interface MenuIntent : GameCommand {

    /** Новый мир в редакторе мира. Стартовый сид выбран заранее, см. [openWorldEditor]. */
    @Serializable
    data class OpenWorldEditor(val seed: String) : MenuIntent {
        override val name get() = "OpenWorldEditor"
        override val detail get() = seed
    }

    @Serializable
    data class OpenSavedWorld(val slot: String) : MenuIntent {
        override val name get() = "OpenSavedWorld"
        override val detail get() = slot
    }

    /**
     * Удалить сохранённый мир. Это команда, а не просто стёртый файл: следующие команды
     * записи («открыть мир X», «сохранить в X») при повторе должны видеть ту же папку миров.
     */
    @Serializable
    data class DeleteWorld(val slot: String) : MenuIntent {
        override val name get() = "DeleteWorld"
        override val detail get() = slot
    }

    /**
     * Открыть геном в редакторе прямо из меню. Так было до экрана «Геномы»; теперь редактор
     * открывается оттуда (GenomesIntent.OpenEditor), а эта команда осталась для .bug
     * прошлых версий — номер команды это формат файла.
     */
    @Serializable
    data class OpenGenomeEditor(val genomeName: String?) : MenuIntent {
        override val name get() = "OpenGenomeEditor"
        override val detail get() = genomeName ?: "new"
    }

    /** Экран «Геномы»: свои и встроенные геномы, редактор, импорт. */
    @Serializable
    data object OpenGenomes : MenuIntent {
        override val name get() = "OpenGenomes"
    }

    /**
     * Импорт геномов из меню — до экрана «Геномы». Теперь импорт там (GenomesIntent), а эти
     * две команды остались для .bug прошлых версий: [GenomeImported] при повторе кладёт файл
     * из приложений сессии, [ImportGenome] при повторе и раньше ничего не делал.
     */
    @Serializable
    data object ImportGenome : MenuIntent {
        override val name get() = "ImportGenome"
    }

    /** См. [ImportGenome] и GenomesIntent.GenomeImported. */
    @Serializable
    data class GenomeImported(val fileName: String, val attachment: String) : MenuIntent {
        override val name get() = "GenomeImported"
        override val detail get() = fileName
    }

    @Serializable
    data class MapImported(val slot: String, val attachment: String) : MenuIntent {
        override val name get() = "MapImported"
        override val detail get() = slot
    }

    @Serializable
    data object OpenGuide : MenuIntent {
        override val name get() = "OpenGuide"
    }

    @Serializable
    data object OpenSettings : MenuIntent {
        override val name get() = "OpenSettings"
    }

    /** Кампания: встроенные уровни и уровни игрока. */
    @Serializable
    data object OpenCampaign : MenuIntent {
        override val name get() = "OpenCampaign"
    }

    @Serializable
    data object OpenSupport : MenuIntent {
        override val name get() = "OpenSupport"
    }

    @Serializable
    data object Exit : MenuIntent {
        override val name get() = "Exit"
    }

    /** Плашка «Оцените на itch.io»: открыть окно оценки игры в браузере. */
    @Serializable
    data object RateGame : MenuIntent {
        override val name get() = "RateGame"
    }

    /**
     * Ссылка на сообщество в углу меню. [service] — «telegram» или «discord»: выбран экраном по
     * языку игры до команды (CommunityLink.forLanguage), повтор настройки не читает.
     */
    @Serializable
    data class OpenCommunity(val service: String) : MenuIntent {
        override val name get() = "OpenCommunity"
        override val detail get() = service
    }

    companion object {
        /** Кнопка нового мира: сид решается здесь, чтобы ехать в команде. */
        fun openWorldEditor(): OpenWorldEditor = OpenWorldEditor(WorldEditorIntent.newSeed().seed)
    }
}

class MenuViewModel(
    val simulationSystem: SingleThreadSimulationSystem = DISingleThreadSimulationContainer.simulationSystem,
    val renderSystem: RenderSystem = DISingleThreadSimulationContainer.renderSystem,
    val userCommandManager: UserCommandManager = DISingleThreadSimulationContainer.userCommandManager,
    val worldTerrainManager: WorldTerrainManager = DISingleThreadSimulationContainer.worldTerrainManager,
    val worldGenerator: WorldGenerator = WorldGenerator(),
    val genomeManager: GenomeManager = DISingleThreadSimulationContainer.genomeManager
) {

    private val navigation = DIGameGlobalContainer.navigationCommandsManager

    /** Перетащенную карту не удалось открыть — экран называет файл. */
    var onMapImportFailed: ((fileName: String) -> Unit)? = null

    private var tiltX = 0f
    private var tiltY = 0f

    private val maxTilt = 1.2f // максимальный «угол» в условных единицах
    private val sensitivity = 3.8f // насколько быстро набирается наклон
    private val damping = 0.92f // затухание (чтобы возвращалось в центр)

    /** Сохранённые миры для окна выбора. Запрос, а не команда: игру он не меняет. */
    fun savedWorlds(): List<SavedMap> = MapSave.listMaps()

    /**
     * Единственный вход для действий игрока в меню.
     *
     * В журнале получается две строки на нажатие: намерение ("нажали Настройки") и переход
     * ("экран стал GoSettings"). Это не дубль — это разные слои, и когда переход когда-нибудь
     * окажется заблокирован или перенаправлен, они разойдутся, и в логе это будет видно.
     * Переход — вложенная команда: при повторе его заново делает само намерение.
     */
    fun handle(intent: MenuIntent) = SessionJournal.execute(CommandSource.MENU, intent) { apply(it) }

    private fun apply(intent: MenuIntent) {
        when (intent) {
            is MenuIntent.OpenWorldEditor -> {
                resetLevelState()
                navigation.performCommand(GoWorldEditor(intent.seed))
            }

            is MenuIntent.OpenSavedWorld -> {
                resetLevelState()
                navigation.performCommand(GoSimulation(world = null, genomeName = null, savedWorld = intent.slot))
            }

            is MenuIntent.DeleteWorld -> {
                // При повторе мира может не быть в песочнице: в .bug снимаются только
                // загруженные миры (SessionAttachments), а этот, возможно, не открывали.
                if (!MapSave.delete(intent.slot)) Gdx.app.log(TAG_MAPS, "мира ${intent.slot} нет — удалять нечего")
            }

            is MenuIntent.OpenGenomeEditor -> {
                resetLevelState()
                navigation.performCommand(GoGenomeEditor(intent.genomeName))
            }

            is MenuIntent.OpenGenomes -> {
                resetLevelState()
                navigation.performCommand(GoGenomes)
            }

            // Только из старых .bug, где окно выбора и при записи отработало без журнала.
            is MenuIntent.ImportGenome -> Unit

            // Только из старых .bug: файл приходит из приложений сессии, как и раньше.
            is MenuIntent.GenomeImported -> {
                SessionAttachments.restoreGenome(intent.attachment, intent.fileName)
            }

            is MenuIntent.MapImported -> {
                if (BugReplay.isActive) SessionAttachments.restoreMap(intent.attachment, intent.slot)
                // Снимок уже есть в attachment: не дублируем весь мир второй раз в .bug.
                SessionAttachments.markMapWritten(intent.slot)
                resetLevelState()
                navigation.performCommand(GoSimulation(world = null, genomeName = null, savedWorld = intent.slot))
            }

            // Из гайда открывается обучение — редактор генома с палитрой из DIGenomeEditorContainer.
            // Без сброса после уровня там оставались только его клетки (отчёт 29.11,
            // genomeia-20261129-000840: после «Формулы: плавные волны» — leaf, tail, neuron, muscle),
            // и шаг «Мутация: 2 Leaf в Fat» нельзя было пройти.
            is MenuIntent.OpenGuide -> {
                resetLevelState()
                navigation.performCommand(GoGuide)
            }

            is MenuIntent.OpenSettings -> navigation.performCommand(GoSettings)

            is MenuIntent.OpenSupport -> navigation.performCommand(GoSupport)

            is MenuIntent.Exit -> navigation.performCommand(GoExit)

            is MenuIntent.OpenCampaign -> navigation.performCommand(GoCampaign)

            // Повтор бага браузер не открывает — как ссылки на экране «Об игре».
            is MenuIntent.RateGame -> {
                RatePrompt.onRated()
                if (!BugReplay.isActive) Gdx.net.openURI(ITCH_RATE_URL)
            }

            is MenuIntent.OpenCommunity -> {
                val url = CommunityLink.url(intent.service) ?: return
                if (!BugReplay.isActive) Gdx.net.openURI(url)
            }
        }
    }

    /**
     * Обычная игра после уровня: ни настройки уровня, ни урезанная палитра клеток не должны
     * переезжать в следующую сессию. Палитра живёт в редакторе генома, поэтому сбрасывается
     * здесь, рядом с [SimulationData.resetLevel], а не в самой SimulationData: симуляция
     * про редактор знать не должна.
     *
     * Уровень задаёт палитру при запуске (кампания, «Протестировать»), а вернуть полную
     * некому — без этого после первого кастомного уровня редактор генома навсегда остаётся
     * с чужим списком клеток.
     */
    private fun resetLevelState() {
        DISimulationContainer.simulationData.resetLevel()
        DIGenomeEditorContainer.cellPalette = CellPalette.FULL
    }

    /**
     * Карта открывается через команду, внешний файл остаётся нетронутым. Имя мира — имя
     * файла (занято — «имя (2)»), а если из него не вышло имени — следующий номер.
     */
    fun importMapFile(file: FileHandle) {
        if (BugReplay.isActive) return
        try {
            MapSave.validateImport(file)
            val slot = MapNames.fromFileName(file.nameWithoutExtension())?.let(MapSave::uniqueSlot)
                ?: ((MapSave.listMaps().maxOfOrNull { it.slot.toIntOrNull() ?: 0 } ?: 0) + 1).toString()
            val attachment = SessionAttachments.attachImported("$slot.map") { file.copyTo(it) }
            if (SessionAttachments.dir != null) SessionAttachments.restoreMap(attachment, slot)
            else GameFilePaths.writeAtomically(MapSave.mapFile(slot)) { file.copyTo(it) }
            // Команда означает успешный импорт: ошибка записи цели не должна попасть в повтор.
            handle(MenuIntent.MapImported(slot, attachment))
        } catch (e: Exception) {
            Gdx.app.error(TAG_MAPS, "не удалось открыть ${file.path()}", e)
            onMapImportFailed?.invoke(file.name())
        }
    }

    fun startMenuSimulation() {
        // Контейнер переживает экраны: новый вход в меню не должен добавлять ещё одну сцену.
        simulationSystem.dispose()
        nextSceneTickNanos = 0L
        userCommandManager.startSession(SCENE_SEED)
        // Только геномы сцены: файлы игрока и остальные встроенные здесь не нужны. Сцена из
        // файла добавляет свои сама (MapSave сверяет их побайтно со списком).
        genomeManager.genomes.clear()
        if (!MenuScene.load(DISingleThreadSimulationContainer)) plantZygotes()
        // Темп фона — для рендера тоже: по нему он считает долю тика с первого же снимка
        // (RenderBufferManager.publish), иначе первые секунды интерполяция шла бы под 30 UPS.
        DISingleThreadSimulationContainer.simulationData.targetUPS = SCENE_MAX_UPS
    }

    /** Запасной фон, если готовой сцены нет или она не читается (MenuScene.load): зиготы растут у игрока на глазах. */
    private fun plantZygotes() {
        val width = DISingleThreadSimulationContainer.gridWidth
        val height = DISingleThreadSimulationContainer.gridHeight
        val scale = WorldSpec.MAP_CELLS_PER_WORLD_CELL
        val map = worldGenerator.generateWorld(
            width = (width * scale).toInt(),
            height = (height * scale).toInt(),
            seed = SCENE_SEED
        )
        worldTerrainManager.map = map
        worldTerrainManager.initWorld(gridWidth = width, gridHeight = height)

        val random = Random(SCENE_SEED)
        for ((name, count) in SCENE_GENOMES) {
            val index = genomeManager.addSavedGenome(GenomeCatalog.load(name))
            repeat(count) {
                var x: Float
                var y: Float
                var attempts = 0
                do {
                    check(attempts++ < 1024) { "В фоновой сцене нет свободного места для $name" }
                    x = width * (0.2f + random.nextFloat() * 0.6f)
                    y = height * (0.2f + random.nextFloat() * 0.6f)
                } while (map[(y * scale).toInt()][(x * scale).toInt()])
                userCommandManager.pushInternal(PlayerCommand.Tap(x, y, true, index))
            }
        }
    }

    fun updateFrame(background: io.github.some_example_name.render.microscope.MenuMicroscopeBackground) {
        background.budget.prepareFrame()
        // Сменить режим до сборки снимка: Debug не требует подготовки оптических связей.
        renderSystem.mode = background.budget.mode
        if (isSceneTickDue(System.nanoTime())) simulationSystem.updateTick()
        // И между тиками: рендер сам ведёт клетки от прошлого снимка к текущему
        // (RenderSystem.interpolationLag), так что на 144 Гц фон не дёргается.
        renderSystem.render(background)
    }

    /** Когда положен следующий тик сцены; 0 — ещё ни одного (новая сцена). */
    private var nextSceneTickNanos = 0L

    /**
     * Не больше [SCENE_MAX_UPS] тиков в секунду и не больше одного за кадр.
     *
     * Раньше тик шёл на каждом кадре: на мониторе 144 Гц фон жил впятеро быстрее, чем на
     * телефоне с 30 кадрами, и столько же раз ел процессор, пока игрок просто смотрит на меню.
     * Время здесь влияет только на темп фона: сцена меню не в журнале и не повторяется
     * (её тиков и так было столько, сколько кадров).
     *
     * Догонять отставание нельзя: после свёрнутого окна или медленного кадра шаг сдвигается
     * от текущего момента, а не выдаёт пачку тиков разом. Не больше одного тика за кадр —
     * иначе на слабом телефоне догоняние само раздувало бы кадр.
     */
    private fun isSceneTickDue(now: Long): Boolean {
        val next = nextSceneTickNanos
        if (next != 0L && now - next < 0) return false
        nextSceneTickNanos = if (next == 0L || now - next > SCENE_TICK_NANOS) now + SCENE_TICK_NANOS else next + SCENE_TICK_NANOS
        return true
    }

    fun moveCamera(camera: OrthographicCamera, delta: Float) {
        MenuScene.fit(camera)
        val cx = MenuScene.centerX
        val cy = MenuScene.centerY
        if (Gdx.input.isPeripheralAvailable(Input.Peripheral.Gyroscope)) {
            val rawX = Gdx.input.gyroscopeX
            val rawY = Gdx.input.gyroscopeY

            // Переназначаем оси в зависимости от текущей ориентации экрана
            val (gyroX, gyroY) = when (Gdx.input.rotation) {
                0 -> rawY to rawX          // Portrait (нормально)
                90 -> -rawX to rawY         // Landscape
                180 -> -rawY to -rawX        // Portrait перевёрнутый
                270 -> rawX to -rawY         // Landscape в другую сторону
                else -> rawY to rawX
            }

            // Интегрируем
            tiltX += gyroX * sensitivity * delta
            tiltY += gyroY * sensitivity * delta

            // Затухание
            tiltX *= damping
            tiltY *= damping

            // Ограничение
            tiltX = MathUtils.clamp(tiltX, -maxTilt, maxTilt)
            tiltY = MathUtils.clamp(tiltY, -maxTilt, maxTilt)

            camera.position.set(cx + tiltX, cy - tiltY, 0f)
        } else {
            // fallback на мышь
            val x = (Gdx.input.x.toFloat() / Gdx.graphics.width - 0.5f) * 2f
            val y = (Gdx.input.y.toFloat() / Gdx.graphics.height - 0.5f) * 2f
            camera.position.set(cx + x, cy - y, 0f)
        }
        camera.update()
    }

    internal companion object {
        private const val TAG_MAPS = "MapImport"

        /**
         * Окно оценки на itch.io (та же ссылка, что «Rate this game» на странице игры). Без
         * входа itch сначала просит войти в аккаунт: оценивать могут только вошедшие.
         */
        private const val ITCH_RATE_URL = "https://genomeia-project.itch.io/genomeia/rate?source=game"
        private const val SCENE_SEED = 12L

        /**
         * Предел темпа фоновой сцены, см. [isSceneTickDue]. 15, а не 30 (03.12, просьба автора):
         * фон спокойнее и вдвое дешевле для процессора, пока игрок просто смотрит на меню, а
         * рывков нет — рендер ведёт клетки между тиками (RenderSystem.interpolationLag), теперь
         * через 66 мс вместо 33. Цена — картинка отстаёт от мира на тик, фону это всё равно.
         */
        private const val SCENE_MAX_UPS = 15
        private const val SCENE_TICK_NANOS = 1_000_000_000L / SCENE_MAX_UPS

        /**
         * Состав фоновой сцены: имя встроенного генома и число организмов.
         *
         * Файл обязан быть в ассетах: меню строится первым экраном, и без генома игра падает
         * на старте, ещё до любого действия игрока (отчёт 21.11 — из ассетов убрали Leech, а
         * сцена ссылалась на него). Это ловит MenuSceneGenomesTest.
         */
        internal val SCENE_GENOMES = listOf("bundled/Inchworm" to 5)
    }
}
