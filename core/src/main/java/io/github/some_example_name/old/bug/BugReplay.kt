package io.github.some_example_name.old.bug

import io.github.some_example_name.old.core.localeOfTag
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.files.FileHandle
import io.github.some_example_name.old.commands.GoBack
import io.github.some_example_name.old.commands.GoReplace
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.commands.NavigationCommands
import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.commands.logName
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.core.GameFilePaths
import io.github.some_example_name.old.core.ReplayFileException
import io.github.some_example_name.old.core.GameFiles
import io.github.some_example_name.old.core.BuildInfo
import io.github.some_example_name.old.core.GameVersion
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.journal.CellLabRecord
import io.github.some_example_name.old.journal.Channel
import io.github.some_example_name.old.journal.ControllerKeys
import io.github.some_example_name.old.journal.Fnv
import io.github.some_example_name.old.journal.JournalEntry
import io.github.some_example_name.old.journal.JournalFormat
import io.github.some_example_name.old.journal.PhysicsDeviceUsed
import io.github.some_example_name.old.journal.SessionAttachments
import io.github.some_example_name.old.journal.SessionJournal
import io.github.some_example_name.old.journal.SessionStarted
import io.github.some_example_name.old.journal.SimRestarted
import io.github.some_example_name.old.journal.StateHash
import io.github.some_example_name.old.journal.StateHashed
import io.github.some_example_name.old.features.simulation.SimulationScreen
import io.github.some_example_name.old.journal.WorldStopped
import io.github.some_example_name.old.journal.WorldSaveCommitted
import java.io.File
import java.util.Locale

/**
 * Повтор бага по .bug, присланному игроком.
 *
 * КАК ЗАПУСТИТЬ
 * -------------
 * Положить .bug в папку bug-replay рядом с игрой (при запуске из исходников — в корне
 * проекта) и запустить игру. Если файлов несколько, берётся первый по алфавиту. Пока
 * идёт повтор, игрок только смотрит: живой ввод игнорируется.
 *
 * КАК УСТРОЕН
 * -----------
 * Файлы игрока (геномы, миры, настройки среды) распаковываются в песочницу, и игра на
 * время повтора работает с ними (GameFiles.dataRoot) — у разработчика ничего не
 * перезаписывается.
 *
 * Команды подаются двумя путями, как и записывались:
 *  - UI-команды — отсюда, из потока рендера, по одной и в записанном порядке ([update]).
 *    Команда, нажатая, пока шёл мир, ждёт, пока мир дойдёт до её тика;
 *  - SIM-события — сам поток симуляции забирает в своих тиках: касания мира, клавиши,
 *    сид сессии, рестарт ([forEachCommandAt], [keysAt], [sessionSeed], [restartAt]).
 *
 * Сохранение мира читает мир из потока рендера, поэтому мир держится на тике, где оно
 * случилось у игрока, пока оно не случится и здесь ([mustHold]).
 *
 * ПРОВЕРКА
 * --------
 *  - контрольные суммы журнала из манифеста сверяются с прочитанным файлом — журнал цел;
 *  - те же суммы считаются по командам, которые повтор действительно применил, — всё
 *    применено и в том же порядке;
 *  - хэши состояния мира сверяются в тех же тиках — мир тот же. Первое несовпадение
 *    печатается с эпохой и тиком: дальше этой точки повтору верить нельзя.
 * Итог печатается в консоль и висит в углу экрана.
 */
object BugReplay {

    @Volatile
    var isActive = false
        private set

    /** Сейчас команду подаёт повтор, а не живой ввод. Только поток рендера. */
    var isInjecting = false
        private set

    /** Тик мира поданной сейчас команды по записи (-1 — команда без мира); см. SessionJournal.commandTick. */
    var injectedTick = -1
        private set

    private var source: File? = null
    private var manifest: Map<String, String> = emptyMap()
    /** Для съёмки исходного интерфейса на стенде, без смены платформы симуляции. */
    val recordedPlatform: String? get() = manifest["platform"]

    internal fun <T> divisionLinks(links: Map<Int, T>): Map<Int, T> =
        if (isActive) replayDivisionLinks(links, manifest) else links

    private var started = false

    private var uiEntries: List<JournalEntry> = emptyList()

    /** Следующая UI-команда. Пишет поток рендера, читает и поток симуляции ([mustHold]). */
    @Volatile private var cursor = 0
    private val closingCommands = HashMap<JournalEntry, Int>()
    private class WorldEnd(val epoch: Int, val tick: Int)
    @Volatile private var closingWorld: WorldEnd? = null
    private var worldSaves = ReplayWorldSaves(emptyList())
    /** Где записать мир и остановиться: ключ genomeia.replaySaveAt, см. ReplaySaves. */
    private var stopSaves = ReplaySaves.parse(null)
    /** Хэши эпох, где мир уже снят повтором (ReplaySaves): после снимка мир не игрока, сверять нечего. */
    private var hashesAfterSave = 0
    internal var injectedSave: ReplayWorldSaves.Attempt? = null
        private set
    internal val replayingCrash get() = manifest["kind"] == BugKind.CRASH.label
    private var completeJournal = true
    private var fileError: String? = null
    internal fun fileFailure(message: String) {
        fileError = message
        note(message)
    }

    private val epochs = HashMap<Int, SimEpoch>()
    private var finalEpoch = 0
    private var finalTick = -1

    private var uiTotal = 0
    private var uiApplied = 0
    private var uiHash = Fnv.OFFSET
    private var expectedUiHash = Fnv.OFFSET
    private var skipped = 0

    private val simLock = Any()
    private var simApplied = 0
    private var simHash = Fnv.OFFSET
    private var simTotal = 0
    private var expectedSimHash = Fnv.OFFSET

    @Volatile private var hashesOk = 0
    @Volatile private var firstMismatch: String? = null

    /**
     * Мир встал на последнем тике записи — тик досчитан целиком. Только по этому повтор
     * и заканчивается: номер тика растёт в НАЧАЛЕ тика, и «дошли до тика» ещё не значит
     * «досчитали его» — краш внутри последнего тика иначе случился бы уже после конца
     * повтора и записался бы новым .bug, как обычный.
     */
    @Volatile private var heldAtEnd = false

    /** Краш, до которого дошёл повтор: где и что. */
    @Volatile private var crash: String? = null
    @Volatile private var crashMatched = false

    private val notes = ArrayList<String>()
    private var lastProgressNanos = 0L
    private var lastSeenTick = Int.MIN_VALUE
    @Volatile private var finished = false

    /**
     * Итог повтора: null — ещё идёт (или не начинался), true — всё применено, все суммы
     * и хэши сошлись. Для стендов проверки.
     */
    @Volatile
    var result: Boolean? = null
        private set

    /** Итог для угла экрана; пока идёт повтор — прогресс. */
    @Volatile
    var status: String = ""
        private set

    /** Гнать мир на максимальной скорости — по умолчанию да: повтор нужен, а не просмотр. */
    private val fast = System.getProperty("genomeia.replaySpeed") != "recorded"
    // Два повтора могут расходиться с игроком на одном тике, но по-разному.
    // Для сравнения между воркерами выводим и фактические хэши после первого расхождения.
    private val traceHashes = System.getProperty("genomeia.replayTraceHashes") == "1"

    // ==================== Подготовка ====================

    /**
     * Первый по алфавиту .bug в папке повтора, или null — повтора нет.
     *
     * -Dgenomeia.replay=<путь к .bug> — повторить этот файл, -Dgenomeia.replay=off — не
     * повторять ничего (стенды проверок не должны подхватывать чужой .bug из папки).
     */
    fun findInbox(): FileHandle? {
        when (val forced = System.getProperty("genomeia.replay")) {
            null, "" -> Unit
            "off" -> return null
            else -> return Gdx.files.absolute(forced).takeIf { it.exists() }
        }
        val dir = GameFiles.replayInboxDir() ?: return null
        if (!dir.isDirectory) return null
        return dir.list(".${BugFile.EXTENSION}").filter { !it.isDirectory }.minByOrNull { it.name() }
    }

    /**
     * Распаковать .bug и переключить игру на файлы игрока. Звать до того, как кто-либо
     * прочитает геномы или настройки среды, — то есть до контейнеров зависимостей.
     *
     * @return false — файл не читается; игра запускается как обычно.
     */
    fun prepare(bug: FileHandle): Boolean = try {
        val file = bug.file()
        val parent = GameFilePaths.child(file.absoluteFile.parentFile, SANDBOX_DIR)
        val sandbox = GameFilePaths.child(parent, file.nameWithoutExtension)
        // Предыдущий повтор мог оставить файлы. Проверяем каждый путь до спуска в каталог.
        if (sandbox.exists()) clearSandbox(sandbox)
        val unpacked = File(sandbox, "bug")
        BugFile.unpack(file, unpacked)

        manifest = File(unpacked, BugFile.MANIFEST).takeIf { it.exists() }
            ?.let { BugFile.parseManifest(it.readBytes()) } ?: emptyMap()

        // Данные игрока: снимки из .bug — в корень данных песочницы.
        val data = File(sandbox, "data")
        val attachments = File(unpacked, BugFile.ATTACHMENTS)
        for (dir in listOf(GameFiles.GENOMES, GameFiles.SETTINGS, GameFiles.MAPS)) {
            File(attachments, dir).takeIf { it.isDirectory }?.copyRecursively(File(data, dir), overwrite = true)
            File(data, dir).mkdirs()
        }
        GameFiles.dataRoot = Gdx.files.absolute(data.absolutePath)
        SessionAttachments.useForReplay(Gdx.files.absolute(attachments.absolutePath))

        loadJournal(File(unpacked, BugFile.JOURNAL))
        stopSaves = ReplaySaves.parse(System.getProperty(ReplaySaves.PROPERTY))
        source = file
        isActive = true
        printHeader()
        true
    } catch (e: Exception) {
        Gdx.app.error(TAG, "не удалось подготовить повтор ${bug.path()}", e)
        result = false
        SessionAttachments.stop()
        GameFiles.dataRoot = null
        isActive = false
        false
    }

    private fun clearSandbox(file: File) {
        if (file.isDirectory) {
            val children = checkNotNull(file.list()) { "Не удалось прочитать ${file.path}" }
            for (name in children) clearSandbox(GameFilePaths.child(file, name))
        }
        check(file.delete()) { "Не удалось очистить ${file.path}" }
    }

    /** После контейнеров и до первого экрана: окружение игрока, которое влияет на вёрстку. */
    fun applyEnvironment() {
        if (!isActive) return
        manifest["locale"]?.takeIf { it.isNotBlank() }?.let {
            DIGameGlobalContainer.setLanguage(localeOfTag(it))
        }
    }

    /** Стартовый экран выставлен — можно подавать команды. */
    fun begin() {
        if (!isActive) return
        started = true
        lastProgressNanos = System.nanoTime()
        status = "REPLAY: старт"
    }

    private fun loadJournal(file: File) {
        val result = file.inputStream().use { JournalFormat.read(it) }
        if (result.truncated) note("журнал оборван (краш посреди записи) — повтор до места обрыва")
        if (result.unknownTypes > 0) note("в журнале ${result.unknownTypes} команд неизвестных типов — .bug из другой версии игры?")

        val ui = ArrayList<JournalEntry>()
        var uiCheck = Fnv.OFFSET
        var simCheck = Fnv.OFFSET
        var simCount = 0
        var lastUi: JournalEntry? = null
        worldSaves = ReplayWorldSaves(result.entries)
        for (entry in result.entries) {
            if (entry.channel == Channel.UI) {
                if (entry.nested) continue
                ui += entry
                lastUi = entry
                uiCheck = JournalFormat.hashUi(uiCheck, entry.typeId, entry.payload)
            } else {
                if (entry.command == WorldStopped && lastUi != null && lastUi.epoch == entry.epoch) {
                    closingCommands[lastUi] = entry.tick
                }
                simCount++
                simCheck = JournalFormat.hashSim(simCheck, entry.epoch, entry.tick, entry.typeId, entry.payload)
                // Стенд гайда живёт в потоке экрана: его SIM-события идут в том же
                // порядке, что навигация, и не двигают эпоху основного мира.
                if (entry.command is CellLabRecord) ui += entry
                else epochs.getOrPut(entry.epoch) { SimEpoch() }.add(entry)
            }
            if (entry.command !is CellLabRecord && entry.tick >= 0 && (entry.epoch > finalEpoch || (entry.epoch == finalEpoch && entry.tick > finalTick))) {
                finalEpoch = entry.epoch
                finalTick = entry.tick
            }
        }
        // Где игрок был, когда случился баг: тик из манифеста может быть позже последней
        // записи (мир шёл, а команд не было).
        val reportEpoch = manifest["final.epoch"]?.toIntOrNull()
        val reportTick = manifest["final.tick"]?.toIntOrNull()
        if (reportEpoch != null && reportTick != null && reportTick >= 0 &&
            (reportEpoch > finalEpoch || (reportEpoch == finalEpoch && reportTick > finalTick))
        ) {
            finalEpoch = reportEpoch
            finalTick = reportTick
        }

        uiEntries = ui
        uiTotal = ui.count { it.channel == Channel.UI }
        expectedUiHash = uiCheck
        expectedSimHash = simCheck
        simTotal = simCount

        // Журнал против манифеста: файл дошёл целым и это ровно та запись.
        fun matches(key: String, actual: String) = manifest[key]?.let { it == actual } ?: true
        completeJournal = !result.truncated && result.unknownTypes == 0 &&
            matches("journal.complete", "true") && matches("journal.unregistered", "0") &&
            matches("journal.ui", uiTotal.toString()) && matches("journal.sim", simCount.toString()) &&
            matches("journal.uiHash", Fnv.hex(uiCheck)) && matches("journal.simHash", Fnv.hex(simCheck))
        if (!completeJournal) note("Журнал неполон или расходится с манифестом. Полноту повтора подтвердить нельзя.")
    }

    // ==================== Поток рендера: UI-команды ====================

    /** Каждый кадр, до отрисовки экрана. */
    fun update(separateLastCommands: Boolean = false) {
        if (!isActive || !started || finished) return
        if (fileError != null) return finish()
        if (fast) DISimulationContainer.simulationData.maxSpeed = true

        val deadline = System.nanoTime() + FRAME_BUDGET_NS
        while (cursor < uiEntries.size) {
            val entry = uiEntries[cursor]
            if (!gateOpen(entry)) break
            cursor++
            inject(entry)
            lastProgressNanos = System.nanoTime()
            // Стенд с кадрами повтора: последние правки редактора видны по отдельности.
            if (separateLastCommands && uiEntries.size - cursor <= 3) break
            // После перехода экрану нужен кадр: show/resize и первая отрисовка.
            if (fileError != null || entry.command is NavigationCommands || entry.command is SimulationIntent.SaveWorld || System.nanoTime() > deadline) break
        }

        val tick = SessionJournal.simTick?.invoke()
        if (tick != null && tick != lastSeenTick) {
            lastSeenTick = tick
            lastProgressNanos = System.nanoTime()
        }

        if (!stopSaves.isEmpty && stepSaves()) {
            finish()
        } else if (cursor >= uiEntries.size && worldReachedEnd()) {
            finish()
        } else if (System.nanoTime() - lastProgressNanos > STALL_NS) {
            note("повтор застрял на команде ${cursor + 1} из ${uiEntries.size}: ${uiEntries.getOrNull(cursor)?.describe()}")
            finish()
        } else {
            status = progressLine()
        }
    }

    /**
     * Можно ли подать UI-команду. Нажатая без мира — сразу. Нажатая в мире — когда мир
     * дойдёт до её эпохи и тика. Сохранение мира — ровно на тике, где оно случилось у
     * игрока: мир там держится (см. [mustHold]).
     */
    private fun gateOpen(entry: JournalEntry): Boolean {
        if (entry.command is CellLabRecord || entry.tick < 0) return true
        val clock = SessionJournal.simTick ?: return true
        val epoch = SessionJournal.epoch
        if (epoch != entry.epoch) return epoch > entry.epoch
        val tick = clock()
        val session = epochs[epoch]
        // Старые журналы не писали WorldStopped. При закрытии экрана симуляции
        // они всё ещё содержат события мира, случившиеся за время перехода.
        val closesOldWorld = session?.stop == null && (entry.command is GoReplace || entry.command == GoBack) &&
            DIGameGlobalContainer.game.screen is SimulationScreen
        val lastTick = closingCommands[entry] ?: if (closesOldWorld) session?.lastTick else null
        if (lastTick != null) {
            val end = maxOf(entry.tick, lastTick)
            if (closingWorld == null) closingWorld = WorldEnd(epoch, end)
            if (tick < end) return false
            // tickCounter уже увеличен в начале тика. Дождаться его хэша до остановки потока.
            DISimulationContainer.simulationSystem.betweenTicks { }
            return true
        }
        if (entry.command is SimulationIntent.SaveWorld) {
            val barrier = worldSaves[entry]?.tick
            if (barrier != null) return tick == barrier
        }
        return tick >= entry.tick
    }

    private fun inject(entry: JournalEntry) {
        val command = entry.command
        if (command == null) {
            skipped++
            note("команда неизвестного типа ${entry.typeId} пропущена")
            return
        }
        isInjecting = true
        injectedTick = entry.tick
        injectedSave = worldSaves[entry]
        try {
            val handled = when (command) {
                is NavigationCommands -> {
                    DIGameGlobalContainer.navigationCommandsManager.performCommand(command)
                    true
                }
                else -> (DIGameGlobalContainer.game.screen as? ReplayTarget)?.replay(command) ?: false
            }
            if (handled) {
                if (entry.command is CellLabRecord) consume(entry)
                else {
                    uiApplied++
                    uiHash = JournalFormat.hashUi(uiHash, entry.typeId, entry.payload)
                }
            } else {
                skipped++
                val screen = DIGameGlobalContainer.game.screen?.let { it::class.simpleName } ?: "нет экрана"
                note("команду ${command.logName} некому выполнить (экран $screen) — повтор разошёлся с записью")
            }
        } catch (e: ReplayFileException) {
            fileFailure(e.message ?: "ошибка файлов повтора")
        } finally {
            closingWorld = null
            injectedSave = null
            injectedTick = -1
            isInjecting = false
        }
    }

    private fun worldReachedEnd(): Boolean {
        SessionJournal.simTick ?: return true
        val epoch = SessionJournal.epoch
        if (epoch != finalEpoch) return epoch > finalEpoch
        return finalTick < 0 || heldAtEnd
    }

    /**
     * Точки записи мира (ReplaySaves) — из потока рендера, каждый кадр. Мир держит [mustHold], пока точка не записана;
     * сам снимок идёт тем же путём, что кнопка «Сохранить» (превью — следующим кадром), а журнал повтора его узнаёт по слоту
     * ([onWorldSaveFinished]). true — записана последняя точка: повтор на этом кончается.
     */
    private fun stepSaves(): Boolean {
        // Все точки записаны (или не вышли) — повтор кончается здесь, мир стоит на тике последней.
        val point = stopSaves.next() ?: return true
        val tick = SessionJournal.simTick?.invoke()
        if (point.state == ReplaySaves.WAITING) {
            val epoch = SessionJournal.epoch
            if (tick != null && (epoch > point.epoch || (epoch == point.epoch && tick >= point.tick))) {
                if (epoch > point.epoch) {
                    point.error = "эпоха ${point.epoch} кончилась раньше тика ${point.tick}"
                    point.state = ReplaySaves.DONE
                } else {
                    point.state = ReplaySaves.SAVING
                    val screen = DIGameGlobalContainer.game.screen
                    val started = (screen as? ReplayTarget)?.saveWorldForReplay(point.slot) { slot -> onReplaySaved(point, slot) } ?: false
                    if (!started) {
                        point.error = "экран ${screen?.let { it::class.simpleName } ?: "нет"} не пишет мир"
                        point.state = ReplaySaves.DONE
                    }
                }
                point.error?.let { note("мир не записан: ${it}") }
            }
        }
        return stopSaves.allDone
    }

    /** Мир точки [point] записан в слот [slot] (null — не вышло). Поток рендера, кадр превью. */
    private fun onReplaySaved(point: ReplaySaves.Point, slot: String?) {
        try {
            when {
                slot == null -> point.error = "запись не вышла — см. лог MapSave"
                point.savedTick < 0 -> point.error = "снимок прошёл мимо повтора"
                else -> {
                    stopSaves.publish(point, source)
                    println("[$TAG] мир записан: эпоха ${point.epoch}, тик ${point.savedTick} — ${point.file}")
                }
            }
        } catch (e: Exception) {
            point.error = "не удалось скопировать мир рядом с .bug: ${e.message}"
        }
        point.error?.let { note("мир на эпохе ${point.epoch} тике ${point.tick} не записан: $it") }
        point.state = ReplaySaves.DONE
        lastProgressNanos = System.nanoTime()
    }

    private fun finish() {
        finished = true
        val world = SessionJournal.simTick != null
        if (world) DISimulationContainer.simulationData.isPlay = false
        // Повтор встал на последней точке записи мира (ReplaySaves), а не в конце записи: журнал применён до неё.
        val stopped = !stopSaves.isEmpty && stopSaves.allDone && !(cursor >= uiEntries.size && worldReachedEnd())

        val report = buildString {
            appendLine("=== Повтор бага закончен: ${source?.name} ===")
            if (stopped) appendLine("Остановлен на записи мира (${ReplaySaves.PROPERTY}): команды и события — до этого места")
            appendLine("UI-команды: применено $uiApplied из $uiTotal" + when {
                stopped -> ""
                uiApplied == uiTotal && uiHash == expectedUiHash -> ", контрольная сумма совпала"
                else -> ", контрольная сумма НЕ совпала"
            })
            val (simDone, simSum) = synchronized(simLock) { simApplied to simHash }
            appendLine("SIM-события: применено $simDone из $simTotal" + when {
                stopped -> ""
                simDone == simTotal && simSum == expectedSimHash -> ", контрольная сумма совпала"
                else -> ", контрольная сумма НЕ совпала"
            })
            stopSaves.describe(this)
            if (hashesAfterSave > 0) appendLine("После записи мира хэшей не сверялось: $hashesAfterSave (снимок уплотняет мир физики — мир уже не игрока)")
            val mismatch = firstMismatch
            appendLine(
                when {
                    mismatch != null -> "Состояние мира: РАЗОШЛОСЬ — $mismatch (всего сошлось $hashesOk)"
                    hashesOk == 0 && oldHashNoted -> "Состояние мира: не сверялось — хэши в записи старой формулы"
                    else -> "Состояние мира: сверок $hashesOk, все совпали"
                }
            )
            if (skipped > 0) appendLine("Пропущено команд: $skipped")
            notes.forEach { appendLine("  ! $it") }
            crash?.let {
                if (crashMatched) appendLine("Совпала подпись краша: $it")
                else appendLine("Краш при повторе не подтверждён подписью исходного отчёта: $it")
            }
            if (crash == null && manifest["kind"] == BugKind.CRASH.label) {
                appendLine("Краш НЕ воспроизвёлся: ${manifest["crash.exception"] ?: "?"}: ${manifest["crash.message"] ?: ""} — исправлен, или повтор разошёлся с записью")
            }
            if (world && crash == null) appendLine("Мир остановлен на тике ${SessionJournal.simTick?.invoke()} (эпоха ${SessionJournal.epoch}).")
        }
        println(report)
        status = report.trim()

        val (simDone, simSum) = synchronized(simLock) { simApplied to simHash }
        val worldMatch = completeJournal && !oldHashNoted && fileError == null && skipped == 0 && firstMismatch == null
        val commandsMatch = worldMatch && uiApplied == uiTotal && uiHash == expectedUiHash
        // Повтор краша удался, если краш случился снова; повтор отчёта — если мир дошёл
        // до конца записи, применив всё. События тика, в котором упало, применены не все.
        // Остановленный на записи мира — если до неё всё сошлось и мир записан.
        result = if (stopped) worldMatch && crash == null && stopSaves.allSaved else commandsMatch && stopSaves.allSaved && if (manifest["kind"] == BugKind.CRASH.label) {
            crashMatched
        } else {
            crash == null && simDone == simTotal && simSum == expectedSimHash
        }

        // Дальше — обычная игра поверх состояния игрока, но уже без записи.
        isActive = false
        SessionAttachments.stop()
        (DIGameGlobalContainer.game.screen as? ReplayTarget)?.onReplayFinished()
    }

    /** Читать буфер кадра дорого. Стенду нужны лишь последние команды и конец мира. */
    fun nearEndForCapture(): Boolean {
        if (finished) return true
        if (uiEntries.size - cursor > 3) return false
        val tick = SessionJournal.simTick?.invoke() ?: return true
        return SessionJournal.epoch == finalEpoch && tick >= finalTick - 40
    }

    private fun progressLine(): String {
        val world = SessionJournal.simTick?.let { " · эпоха ${SessionJournal.epoch} тик ${it()}" } ?: ""
        val mismatch = if (firstMismatch != null) " · СОСТОЯНИЕ РАЗОШЛОСЬ" else " · хэшей сошлось $hashesOk"
        return "REPLAY: команда $cursor/${uiEntries.size}$world$mismatch"
    }

    /** Заметка в итог повтора и в консоль. */
    fun note(text: String) {
        notes += text
        println("[$TAG] $text")
    }

    // ==================== Поток симуляции: SIM-события ====================

    /** Сид сессии [epoch] из записи. */
    fun sessionSeed(epoch: Int): Long? {
        val entry = epochs[epoch]?.seed ?: return null
        consume(entry)
        return (entry.command as SessionStarted).seed
    }

    /** Был ли у игрока рестарт в этом тике. */
    fun restartAt(epoch: Int, tick: Int): Boolean {
        val entry = epochs[epoch]?.restart ?: return false
        if (entry.tick != tick) return false
        consume(entry)
        return true
    }

    /** Новая маска клавиш, если в этом тике она у игрока менялась. */
    fun keysAt(epoch: Int, tick: Int): Int? {
        val entry = epochs[epoch]?.keys?.get(tick) ?: return null
        consume(entry)
        return (entry.command as ControllerKeys).mask
    }

    /** Физика мира у игрока с этого тика — на карте (true) или на процессоре, если в этом тике выбор менялся (PhysicsDeviceUsed). */
    fun gpuPhysicsAt(epoch: Int, tick: Int): Boolean? {
        val entry = epochs[epoch]?.devices?.get(tick) ?: return null
        consume(entry)
        return (entry.command as PhysicsDeviceUsed).gpu
    }

    private var deviceNoted = false

    /**
     * Повтор считает физику не на том, на чём она шла у игрока ([recorded] — карта или процессор, [used] — здесь): нет карты,
     * не завелась или ключ разработчика. Закон карты после событий другой, чем у Kotlin, в любом режиме: с вариантом Б учёт
     * событий посреди тика — в конце подшага, а с 30.11 (шаг 1 нового закона Kotlin) и широкая фаза — у карты после событий
     * пары перестраиваются целиком, у Kotlin по месту; поэтому мир разойдётся на первом тике с событием — один раз в итог.
     * Прежде запись по-старому (-Dcuda.eventsB=0) сходилась и на процессоре.
     */
    fun noteDevice(recorded: Boolean, used: Boolean) {
        if (deviceNoted) return
        deviceNoted = true
        fun dev(gpu: Boolean) = if (gpu) "на видеокарте" else "на процессоре"
        val device = manifest["physics.device"] ?: "?"
        note("у игрока физика мира шла ${dev(recorded)} ($device), а повтор считает ${dev(used)} — мир разойдётся на первом " +
            "тике с событием (разрыв, гибель, пробуждение, новое тело): закон карты после событий другой")
    }

    /** Касания мира, применённые у игрока в этом тике, в том же порядке. */
    inline fun forEachCommandAt(epoch: Int, tick: Int, action: (PlayerCommand) -> Unit) {
        val list = commandsAt(epoch, tick) ?: return
        for (entry in list) {
            consumeEntry(entry)
            action(entry.command as PlayerCommand)
        }
    }

    @PublishedApi
    internal fun commandsAt(epoch: Int, tick: Int): List<JournalEntry>? = epochs[epoch]?.commands?.get(tick)

    @PublishedApi
    internal fun consumeEntry(entry: JournalEntry) = consume(entry)

    // Поток симуляции. Даже в короткой записи до первой сверки пропущенная
    // посадка означает расхождение, а не успешный повтор или краш игрока.
    internal fun missingGenome(epoch: Int, tick: Int, index: Int) {
        if (firstMismatch == null) {
            firstMismatch = "эпоха $epoch, тик $tick: в повторе нет генома с индексом $index"
        }
    }

    /**
     * Сверить хэш состояния мира с записанным в этом тике. При расхождении — какие части
     * мира разошлись (StateHash.partNames).
     */
    fun checkStateHash(epoch: Int, tick: Int, actual: StateHash.Result, names: List<String>) {
        val entry = epochs[epoch]?.hashes?.get(tick) ?: return
        consume(entry)
        val expected = entry.command as StateHashed
        // Мир этой эпохи повтор уже снял (ReplaySaves): снимок уплотнил мир физики, биты дальше не игрока.
        if (stopSaves.savedIn(epoch)) {
            hashesAfterSave++
            return
        }
        if (expected.version != StateHash.VERSION) {
            // Хэш другой формулы: сравнивать нечего — разошлось бы всегда.
            if (!oldHashNoted) {
                oldHashNoted = true
                note("хэши состояния записаны формулой версии ${expected.version}, а игра считает версией ${StateHash.VERSION} — сверка мира пропущена")
            }
            return
        }
        if (traceHashes) println("REPLAY_HASH $epoch $tick ${Fnv.hex(expected.hash)} ${Fnv.hex(actual.hash)}")
        if (expected.hash == actual.hash) {
            hashesOk++
        } else if (firstMismatch == null) {
            val parts = StateHash.diff(names, expected.parts.toLongArray(), actual.parts)
            firstMismatch = "эпоха $epoch, тик $tick: разошлись ${parts.joinToString().ifEmpty { "?" }}"
            println("[$TAG] СОСТОЯНИЕ МИРА РАЗОШЛОСЬ: $firstMismatch, запись ${Fnv.hex(expected.hash)}, повтор ${Fnv.hex(actual.hash)}")
        }
    }

    /** Контрольная сумма изолированного мира гайда; запись уже учтена inject. */
    fun checkCellLabHash(key: String, tick: Int, expected: Long, actual: Long, version: Int) {
        if (version != StateHash.VERSION) {
            oldHashNoted = true
            note("версия хэша стенда $key: $version, ожидается ${StateHash.VERSION}")
            return
        }
        if (expected == actual) hashesOk++
        else if (firstMismatch == null) {
            firstMismatch = "стенд $key, тик $tick"
            println("[$TAG] СОСТОЯНИЕ СТЕНДА РАЗОШЛОСЬ: $firstMismatch")
        }
    }

    @Volatile private var oldHashNoted = false

    /**
     * Держать ли мир на этом тике: впереди сохранение, которого ещё не было, или запись
     * кончилась (мир встаёт там же, где был игрок, когда случился баг).
     */
    fun mustHold(epoch: Int, tick: Int): Boolean {
        if (!started) return true
        if (uiCommandPending(epoch, tick)) return true
        // Точка записи мира разработчиком (ReplaySaves): тик досчитан — ждать, пока поток рендера его снимет.
        if (stopSaves.mustHold(epoch, tick)) return true
        val save = epochs[epoch]?.nextSaveTick()
        if (save != null && tick >= save) return true
        if (epoch == finalEpoch && finalTick >= 0 && tick >= finalTick) {
            heldAtEnd = true
            return true
        }
        return false
    }

    /**
     * Поток рендера ещё не подал UI-команду, нажатую у игрока на этом тике или раньше.
     *
     * Кнопки игрок жмёт в потоке рендера, и у него они ложатся между тиками того мира,
     * который он видит. При повторе поток рендера подаёт команды по кадрам (переход
     * экрана — целый кадр), и без этой остановки мир успевал уйти вперёд. Пока игрок
     * был, например, в редакторе генома, его мир стоял на паузе на одном тике, а при
     * повторе за десятки кадров правок генома мир убегал бы на десятки тиков, и выбранный
     * в конце геном доставался бы уже не тому касанию.
     */
    private fun uiCommandPending(epoch: Int, tick: Int): Boolean {
        if (finished) return false
        // Держим и во время самого перехода: курсор UI уже сдвинут, а старый поток
        // мира ещё работает, пока новый экран создаётся в потоке рендера.
        closingWorld?.let { if (it.epoch == epoch) return tick >= it.tick }
        val entry = uiEntries.getOrNull(cursor) ?: return false
        // Сохранение мира подаётся не «с тика», а ровно на тике, где оно случилось
        // (gateOpen), и мир до него довозит свой барьер. Держать мир здесь — значит не
        // дать ему дойти до этого тика: повтор встал бы навсегда.
        if (entry.command is SimulationIntent.SaveWorld && worldSaves[entry]?.tick != null) return false
        return entry.tick >= 0 && entry.epoch == epoch && entry.tick <= tick
    }

    /** Сохранение мира случилось (или упало) — отпустить мир. Зовётся между тиками. */
    fun onWorldSaveFinished(slot: String, tick: Int) {
        // Запись самого повтора (ReplaySaves): у игрока её не было, в журнале её нет.
        if (stopSaves.onSaved(slot, tick)) return
        val entry = epochs[SessionJournal.epoch]?.takeSave()
        if (entry == null || entry.tick != tick || (entry.command as WorldSaveCommitted).slot != slot) {
            fileFailure("не совпал снимок сохранения $slot на тике $tick")
            return
        }
        consume(entry)
    }

    fun onWorldStopped(epoch: Int, tick: Int) {
        val entry = epochs[epoch]?.stop ?: return
        if (entry.tick != tick) fileFailure("мир закрыт на тике $tick, в журнале ${entry.tick}")
        consume(entry)
    }

    /** Повтор дошёл до краша. */
    fun onCrash(thread: Thread, error: Throwable) {
        val where = SessionJournal.simTick?.let { " (эпоха ${SessionJournal.epoch}, тик ${it()})" } ?: ""
        crashMatched = manifest["crash.signature"]?.let { it == BugReports.crashSignature(error) } == true
        crash = "поток ${thread.name}$where: $error"
        println("[$TAG] Краш при повторе в потоке ${thread.name}$where: $error")
        // Мир дальше не пойдёт — подводим итог сразу, а не по таймауту «застрял».
        Gdx.app?.postRunnable { if (isActive && !finished) finish() }
    }

    private fun consume(entry: JournalEntry) {
        synchronized(simLock) {
            simApplied++
            simHash = JournalFormat.hashSim(simHash, entry.epoch, entry.tick, entry.typeId, entry.payload)
        }
    }

    private fun printHeader() {
        val recorded = manifest["game"]
        println(buildString {
            appendLine("=== Повтор бага: ${source?.name} ===")
            appendLine("Игра ${recorded ?: "?"}, устройство ${manifest["deviceId"] ?: "?"}, ${manifest["platform"] ?: "?"}, " +
                "экран ${manifest["screen"] ?: "?"}, язык ${manifest["locale"] ?: "?"}")
            appendLine("UI-команд $uiTotal, SIM-событий $simTotal, сессий мира ${epochs.size}, " +
                "конец: эпоха $finalEpoch тик $finalTick")
            manifest["description"]?.takeIf { it.isNotBlank() }?.let { appendLine("Описание: $it") }
        })
        if (recorded != null && recorded != GameVersion.NAME) {
            note("баг записан в версии $recorded, а это ${GameVersion.NAME} — повтор может разойтись")
        }
        noteBuildCommit()
    }

    /**
     * Сборка отчёта против этой. Другой коммит — не ошибка, но расхождение хэшей тогда может
     * быть от разницы сборок, а не от недетерминизма; печатаем, как повторить на той.
     */
    private fun noteBuildCommit() {
        // Движок физики отчёта: мир у Kotlin и Rust побитово один, повтор идёт на движке этого запуска.
        manifest["physics.engine"]?.let { println("[$TAG] Физика отчёта: $it, повтор: ${io.github.some_example_name.physics.RustEngine.name}") }
        // Устройство физики отчёта (карта, драйвер, закон событий): с вариантом Б повтор считает на том же — по журналу
        // (PhysicsDeviceUsed); здесь — что было у игрока и чем можно считать здесь.
        manifest["physics.device"]?.let {
            println("[$TAG] Устройство физики отчёта: $it; здесь: " +
                if (io.github.some_example_name.old.core.PhysicsDevice.isSupported) "можно на карте" else "только процессор")
        }
        val commit = manifest["build.commit"] ?: return
        val dirty = manifest["build.dirty"] == "true"
        println("[$TAG] Сборка отчёта: $commit (${manifest["build.branch"] ?: "?"})" +
            if (dirty) ", с незакоммиченными правками" else "")
        if (commit != "unknown" && commit != BuildInfo.COMMIT) {
            note("отчёт собран из коммита ${commit.take(SHORT_COMMIT)}, а это ${BuildInfo.COMMIT.take(SHORT_COMMIT)} — " +
                "если не повторяется, повторить на той сборке: git worktree add ../bug-${commit.take(SHORT_COMMIT)} $commit")
        }
        if (dirty) note("отчёт собран с незакоммиченными правками: коммит описывает его сборку не целиком")
    }

    private fun JournalEntry.describe(): String =
        "${command?.logName ?: "#$typeId"} (эпоха $epoch, тик $tick)"

    /** SIM-события одной сессии мира, разложенные по тикам. */
    private class SimEpoch {
        var seed: JournalEntry? = null
        var restart: JournalEntry? = null
        var stop: JournalEntry? = null
        var lastTick = -1
        val keys = HashMap<Int, JournalEntry>()
        val devices = HashMap<Int, JournalEntry>()
        val commands = HashMap<Int, MutableList<JournalEntry>>()
        val hashes = HashMap<Int, JournalEntry>()
        private val saves = ArrayDeque<JournalEntry>()

        fun add(entry: JournalEntry) {
            lastTick = maxOf(lastTick, entry.tick)
            when (entry.command) {
                is SessionStarted -> seed = entry
                is SimRestarted -> restart = entry
                WorldStopped -> stop = entry
                is ControllerKeys -> keys[entry.tick] = entry
                is PhysicsDeviceUsed -> devices[entry.tick] = entry
                is StateHashed -> hashes[entry.tick] = entry
                is WorldSaveCommitted -> synchronized(saves) { saves.addLast(entry) }
                is PlayerCommand -> commands.getOrPut(entry.tick) { ArrayList() } += entry
                else -> Unit
            }
        }

        fun nextSaveTick(): Int? = synchronized(saves) { saves.firstOrNull()?.tick }

        fun takeSave(): JournalEntry? = synchronized(saves) { saves.removeFirstOrNull() }
    }

    private const val TAG = "BugReplay"

    /** Сколько знаков коммита печатать: как git log --oneline. */
    private const val SHORT_COMMIT = 7
    private const val SANDBOX_DIR = ".sandbox"
    private const val FRAME_BUDGET_NS = 8_000_000L
    private const val STALL_NS = 15_000_000_000L
}
