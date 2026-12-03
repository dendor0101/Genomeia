package io.github.some_example_name.old.systems.simulation

import com.badlogic.gdx.Gdx
import io.github.some_example_name.old.systems.maps.MapSave
import io.github.some_example_name.old.cells.Zygote
import io.github.some_example_name.old.commands.WorldCommandsManager
import io.github.some_example_name.old.commands.UserCommandManager
import io.github.some_example_name.old.commands.WorldCommandType
import io.github.some_example_name.old.core.DEBUG_CHECKS
import io.github.some_example_name.old.core.DIGameGlobalContainer
import io.github.some_example_name.old.core.PlatformTuning
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import io.github.some_example_name.old.core.DISimulationContainer
import io.github.some_example_name.old.core.DISimulationContainer.threadCount
import io.github.some_example_name.old.core.SubstrateSettings
import io.github.some_example_name.old.entities.CellEntity
import io.github.some_example_name.old.entities.Entity
import io.github.some_example_name.old.entities.LinkEntity
import io.github.some_example_name.old.entities.NeuralLinkEntity
import io.github.some_example_name.old.entities.OrganEntity
import io.github.some_example_name.old.entities.ParticleEntity
import io.github.some_example_name.old.entities.PheromoneEntity
import io.github.some_example_name.old.systems.pheromone.PheromonesManager
import io.github.some_example_name.old.systems.genomics.CellSystem
import io.github.some_example_name.old.systems.genomics.OrganManager
import io.github.some_example_name.old.systems.genomics.genome.GenomeManager
import io.github.some_example_name.old.systems.genomics.library.GenomeCatalog
import io.github.some_example_name.old.systems.physics.CollisionManager.Companion.PARTICLE_MAX_RADIUS
import io.github.some_example_name.old.systems.physics.GridManager
import io.github.some_example_name.old.systems.physics.LinkPhysicsSystem
import io.github.some_example_name.old.systems.physics.ParticlePhysicsSystem
import io.github.some_example_name.old.systems.render.RenderBufferManager
import io.github.some_example_name.old.features.worldeditor.WorldTerrainManager
import io.github.some_example_name.old.systems.genomics.NeuralLinkManager
import io.github.some_example_name.old.physics.bridge.WorldPhysics
import io.github.some_example_name.old.systems.physics.CollisionManager.Companion.PARTICLE_MAX_RADIUS
import io.github.some_example_name.old.systems.genomics.OrganismSpawner
import io.github.some_example_name.old.bug.BugReplay
import io.github.some_example_name.old.journal.CommandSource
import io.github.some_example_name.old.journal.ControllerKeys
import io.github.some_example_name.old.journal.PhysicsDeviceUsed
import io.github.some_example_name.old.core.PhysicsDevice
import io.github.some_example_name.old.journal.Fnv
import io.github.some_example_name.old.journal.SessionJournal
import io.github.some_example_name.old.journal.SessionStarted
import io.github.some_example_name.old.journal.SimRestarted
import io.github.some_example_name.old.journal.StateHash
import io.github.some_example_name.old.journal.StateHashed
import io.github.some_example_name.old.journal.WorldStopped
import io.github.some_example_name.old.journal.WorldSaveCommitted
import io.github.some_example_name.old.systems.rules.WorldRules
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SimulationSystem(
    val gridManager: GridManager,
    val worldCommandsManager: WorldCommandsManager,
    val organManager: OrganManager,
    val organEntity: OrganEntity,
    val cellEntity: CellEntity,
    val linkEntity: LinkEntity,
    val neuralLinkEntity: NeuralLinkEntity,
    val neuralLinkManager: NeuralLinkManager,
    val particleEntity: ParticleEntity,
    val pheromoneEntity: PheromoneEntity,
    val substrateSettings: SubstrateSettings,
    val threadManager: ThreadManager,
    val genomeManager: GenomeManager,
    val particlePhysicsSystem: ParticlePhysicsSystem,
    val linkPhysicsSystem: LinkPhysicsSystem,
    val simulationData: SimulationData,
    val cellSystem: CellSystem,
    val userCommandManager: UserCommandManager,
    val entityList: List<Entity>,
    val renderBufferManager: RenderBufferManager,
    val pheromonesManager: PheromonesManager,
    val worldPhysics: WorldPhysics,
    val worldTerrainManager: WorldTerrainManager,
    /** Настройки мира: часть SimulationData в хэше мира. Перезапуск их не сбрасывает, см. WorldRules. */
    val worldRules: WorldRules
) : MapSave.Host {

    private var simulationThread: Thread? = null

    /** Поток симуляции крутит тики: строить или очищать мир сейчас нельзя (см. SimulationViewModel.startWorld). */
    val isThreadRunning: Boolean get() = threadManager.isRunning

    fun startThread() {
        if (!threadManager.isRunning) {
            threadManager.ensureStarted()
            threadManager.isRunning = true

            // Поток симуляции — это воркер 0, он разбирает чанки наравне с остальными,
            // поэтому получает ровно тот же приоритет. Разъехавшиеся приоритеты на
            // спин-барьере дороже, чем низкий приоритет у всех сразу.
            simulationThread = Thread {
                PlatformTuning.onWorkerThreadStart(0)
                // Мир к этому моменту уже построен (см. SimulationScreen.show), а сессия
                // начинается в потоке симуляции, как и все последующие (рестарт, replay).
                startSession()
                threadManager.runUpdateLoop { updateTick() }
            }.apply {
                isDaemon = true
                name = "Simulation-Main-Thread"
            }
            simulationThread?.start()
        }
    }

    // --- Performance Profiler ---
    //
    // Замер идёт всегда (два nanoTime на фазу — ~0.6 мкс на тик), вывод в CSV включается
    // флагом PROFILE_LOG. Накопители — обычные LongArray по номеру фазы: ни строк,
    // ни хэш-мапы, ни боксинга Double в цикле симуляции.
    /** Открыт для замеров без экрана (PerfCheck): только чтение windowMicros. */
    val profiler = PhaseProfiler()
    private val worldStats = WorldStats()

    /**
     * Только для отладочного стресс-теста, см. applyPeriodicStress. Сид — от сида сессии
     * (resetSessionInput): иначе повтор бага не смог бы повторить, какие клетки стресс
     * убил или разогнал.
     */
    private val debugRandom = java.util.Random()

    /**
     * Тик целиком выполняется под этим локом, см. [betweenTicks].
     *
     * Честный: на максимальной скорости поток симуляции отпускает лок и тут же берёт снова,
     * и нечестный лок мог бы раз за разом доставаться ему, а не ждущему сохранению.
     */
    /** Read-only desktop instrumentation, installed and removed under betweenTicks. */
    var completedTickObserver: (() -> Unit)? = null
    private val tickLock = ReentrantLock(true)

    /**
     * Выполнить [block], пока мир стоит между тиками.
     *
     * Для сохранения и загрузки мира из потока рендера. Пауза через isPlay здесь не годится:
     * цикл обновления крутит несколько тиков подряд, не проверяя её, и снимок мог попасть
     * в середину следующего тика — координаты из одного, списки живых из другого.
     */
    override fun <T> betweenTicks(block: () -> T): T = tickLock.withLock(block)

    /**
     * Подождать, отпустив лок тика: окно уровня (Lua popup) держит поток симуляции, пока
     * игрок его не закроет. Без этого поток рендера вставал бы на [betweenTicks] (пауза,
     * касание мира) и окно закрыть было бы некому — игра висла. Lua зовётся в самом начале
     * тика, до любых правок мира, поэтому всё, что сделают блоки betweenTicks за это время,
     * видит тот же мир, что и между тиками.
     */
    fun <T> waitOutsideTick(block: () -> T): T {
        val held = if (tickLock.isHeldByCurrentThread) tickLock.holdCount else 0
        repeat(held) { tickLock.unlock() }
        try {
            return block()
        } finally {
            repeat(held) { tickLock.lock() }
        }
    }

    fun updateTick() {
        // Повтор бага держит мир на тике: сохранение мира ещё не случилось, или запись
        // кончилась. Ждём вне лока — иначе само сохранение не смогло бы его взять.
        if (BugReplay.isActive && BugReplay.mustHold(SessionJournal.epoch, simulationData.tickCounter)) {
            try {
                Thread.sleep(HOLD_SLEEP_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return
        }
        tickLock.withLock { tick() }
    }

    private fun tick() {
        val tickStart = System.nanoTime()

        if (BugReplay.isActive) {
            // При повторе рестарт берётся из записи — в том тике, где он случился у
            // игрока, а не когда до флага дошёл бы этот поток.
            simulationData.isRestart = false
            if (BugReplay.restartAt(SessionJournal.epoch, simulationData.tickCounter)) {
                restartSim()
                return
            }
        } else if (simulationData.isRestart) {
            SessionJournal.recordSim(CommandSource.SYSTEM, SimRestarted, SessionJournal.epoch, simulationData.tickCounter)
            restartSim()
            return
        }
        // До Lua: уровень спрашивает world("cells") в начале тика, и по этому числу решает
        // победу. Снимок раз в окно профайлера опаздывал на секунды, а между мирами в нём
        // оставалось число клеток прошлого — второй запуск уровня видел cells=2 на тике 0,
        // звал cells() → win() и выбрасывал игрока в редактор.
        updateLiveCounts()

        if (simulationData.isLevel && simulationData.level.hasLua) stepLevelScript()

        simulationData.tickCounter++
        simulationData.timeSimulation += DELTA_SIM_TICK_TIME

        latchControllerKeys()
        latchPhysicsDevice()

        applyPeriodicStress()

        // --- Измерения ---
        profiler.measure(Phase.LINKS) { linkPhysicsSystem.iterateLinksInParallel() }
        profiler.measure(Phase.NEURAL) { neuralLinkManager.iterateInParallel() }
        profiler.measure(Phase.COLLIDE) { processParticleCollision() }
        profiler.measure(Phase.CELLS) { cellSystem.iterateCellInParallel() }
        profiler.measure(Phase.PHEROMONE) { pheromonesManager.iterate() }
        // Физика-библиотека: силы, контакты, движение и копия позиций в ParticleEntity (B1).
        worldPhysics.deepKillOn = !simulationData.debugNoDeepKill
        profiler.measure(Phase.ARRANGE) { worldPhysics.tick() }
        profiler.measure(Phase.WORLD_CMD) { worldCommandsManager.executingCommandsFromTheWorld() }
        profiler.measure(Phase.ORGANS) { organManager.performOrgansNextStage() }
        profiler.measure(Phase.USER_CMD) { userCommandManager.processingCommandsFromUser() }
        profiler.measure(Phase.LAST_WORLD_CMD) { worldCommandsManager.executingLastCommandsFromTheWorld() }
        // Организмы, потерявшие в этом тике последнюю клетку, — после всех команд тика: они
        // ещё читали поля организма. Арены уходят в свободные куски до перестройки сетки,
        // но их частицы уже мертвы, и сетка их пропустит.
        organEntity.deleteEmptiedOrgans()
        // Единственное место, где меняется структура пространственной сетки. Стоит здесь,
        // потому что к этому моменту уже применены все перемещения (фаза 6) и все
        // создания/удаления частиц (фазы 7-10), то есть сетка собирается один раз по
        // финальному состоянию тика. Фазы 1-6 следующего тика читают её только на чтение,
        // поэтому многопоточным фазам не нужно ни блокировок, ни чётно-нечётных ограничений
        // из-за мутации сетки.
        profiler.measure(Phase.REBUILD) { gridManager.rebuild(particleEntity.isAlive, particleEntity.gridId, particleEntity.isInGrid) }

        // Ловит расхождение «частица есть в aliveList, но её нет в сетке или она лежит не
        // в своей клетке» — то самое состояние, в котором частица рисуется, но не
        // сталкивается и не берётся курсором. Стоит здесь, потому что сразу после
        // перестройки инвариант обязан выполняться точно.
        // Клетки организма обязаны лежать в его арене — на этом будет держаться обход
        // организма по диапазону в параллельных фазах. Стоит здесь, вместе с проверкой
        // сетки: обе ловят «сущность есть, но её никто не обсчитывает».
        // Сверки обходят весь мир — раз в DEBUG_VERIFY_PERIOD тиков: каждый тик они стоили ~3.6% главного потока (10.11).
        val verifyNow = DEBUG_CHECKS && simulationData.tickCounter % DEBUG_VERIFY_PERIOD == 0
        if (verifyNow) cellEntity.verifyArenaIntegrity()
        if (verifyNow) organEntity.triangles?.verify(organEntity, linkEntity)

        if (verifyNow) {
            gridManager.verifyIntegrity(
                isAlive = particleEntity.isAlive,
                particleCell = particleEntity.gridId,
                inGrid = particleEntity.isInGrid,
                particles = particleEntity
            )
        }

        // Тик закончен целиком и сетка собрана — самое место для снимка состояния:
        // однопоточно, и ни одна фаза уже ничего не допишет.
        if (simulationData.tickCounter % STATE_HASH_PERIOD == 0) hashState()

        completedTickObserver?.invoke()
        profiler.measure(Phase.RENDER) { renderBufferManager.updateBuffer(profiler.text) }

        // Полный тик меряется отдельно, а не суммой фаз: разница между ним и суммой —
        // это неучтённое время (паузы GC, вытеснение потока планировщиком), и она сама
        // по себе диагностична.
        profiler.record(Phase.TICK, System.nanoTime() - tickStart)

        if (profiler.endTick()) {
            fillWorldStats()
            profiler.flush(worldStats)
            // Отчёт о ленте связей (LinkPhysicsSystem.describeLinkLocality) здесь больше не
            // печатается: при DEBUG_CHECKS он шёл раз в окно профиля по каждому организму и
            // забивал лог и console.log в отчётах (06.11, SM-S928B: 7.2 тыс. строк из 8.2 тыс.).
            // Тронул раскладку — вызвать его вручную.
        }
    }

    /**
     * Стресс жизненного цикла по команде PlayerCommand.SetStress — для проверок
     * (bugReplayCheck -PkillEvery/-PflingEvery/-PspawnEvery). Работает и без DEBUG_CHECKS: проверка должна гонять смерти и рождения на той же
     * сборке, что у игрока. Выключенный стоит три сравнения с нулём за тик.
     *
     * Там же, в начале тика, в однопоточной части: смерть — обычной командой DELETE_CELL,
     * посадка — тем же OrganismSpawner, что у игрока и продюсера. Случайность — из
     * debugRandom с сидом сессии, поэтому повтор делает то же самое.
     */
    private fun applyPeriodicStress() {
        val tick = simulationData.tickCounter
        val kill = simulationData.stressKillEvery
        val fling = simulationData.stressFlingEvery
        val spawn = simulationData.stressSpawnEvery
        if (kill > 0 && tick % kill == 0) killRandomCell()
        if (fling > 0 && tick % fling == 0) flingRandomCell()
        if (spawn > 0 && tick % spawn == 0) spawnRandomOrganism()
    }

    private val stressZygote by lazy { cellEntity.cellList.filterIsInstance<Zygote>().single() }
    private val stressSpawner by lazy { OrganismSpawner(organEntity, cellEntity, genomeManager, stressZygote) }

    private fun spawnRandomOrganism() {
        val genomes = genomeManager.genomes
        var baked = 0
        for (genome in genomes) if (genome.cellsAmount > 0) baked++
        if (baked == 0) return
        // k-й по счёту запечённый — без списка, это и так раз в много тиков.
        var pick = debugRandom.nextInt(baked)
        var genomeIndex = 0
        while (genomes[genomeIndex].cellsAmount <= 0 || pick-- > 0) genomeIndex++
        val margin = 10f
        stressSpawner.spawn(
            genomeIndex = genomeIndex,
            x = margin + debugRandom.nextFloat() * (gridManager.gridWidth - 2 * margin),
            y = margin + debugRandom.nextFloat() * (gridManager.gridHeight - 2 * margin),
            color = stressZygote.defaultColor.toIntBits(),
            radius = PARTICLE_MAX_RADIUS,
            angleCos = 1f,
            angleSin = 0f
        )
    }

    private fun killRandomCell() {
        val alive = cellEntity.aliveList
        if (alive.isEmpty()) return

        val cellIndex = alive.getInt(debugRandom.nextInt(alive.size))
        // Через обычную команду, а не напрямую: удаление клетки тянет за собой снятие
        // связей, освобождение частицы и органа, и всё это должно пройти штатным путём.
        worldCommandsManager.worldCommandBuffer[0].push(
            WorldCommandType.DELETE_CELL,
            cellIndex,
            cellEntity.getGeneration(cellIndex)
        )
    }

    private fun flingRandomCell() {
        val alive = cellEntity.aliveList
        if (alive.isEmpty()) return

        val cellIndex = alive.getInt(debugRandom.nextInt(alive.size))
        val particleIndex = cellEntity.getParticleIndex(cellIndex)
        if (particleIndex == -1) return

        // Прежний предел скорости игры: смещение за тик — HALF_CHUNK_HEIGHT клеток мира. Мир
        // физики получает скорость через WorldPhysics (изменённая игрой vx/vy).
        val angle = debugRandom.nextFloat() * 2f * PI.toFloat()
        particleEntity.setVelocity(particleIndex, cos(angle) * FLING_SPEED, sin(angle) * FLING_SPEED)
    }

    /**
     * Снимок объёма мира на момент закрытия окна усреднения.
     *
     * Считается раз в PROFILE_WINDOW_TICKS тиков, поэтому дороговизна не важна — но всё
     * равно это только вычитания и сумма по 16 спискам.
     *
     * Количества живых сущностей — из [updateLiveCounts]: они обновляются каждый тик,
     * потому что по ним уровень решает победу.
     */
    private fun fillWorldStats() {
        val stats = worldStats

        stats.tick = simulationData.tickCounter.toLong()
        stats.ups = simulationData.ups

        updateLiveCounts()

        stats.gridSize = gridManager.gridSize
        stats.occupiedCells = gridManager.occupiedCells
        stats.maxParticlesInCell = gridManager.maxParticlesInCell

        stats.workers = threadManager.executor.workerCount

        stats.pairCandidatesTotal = SimCounters.take(SimCounters.PAIR_CANDIDATES)
        stats.collisionsTotal = SimCounters.take(SimCounters.COLLISIONS)
        stats.linkedSkipsTotal = SimCounters.take(SimCounters.LINKED_SKIPS)
        stats.contactsTotal = SimCounters.take(SimCounters.CONTACTS)
        stats.linkBreaksTotal = SimCounters.take(SimCounters.LINK_BREAKS)
        stats.linkAnglesTotal = SimCounters.take(SimCounters.LINK_ANGLES)

        // Занятость снимается по всем фазам разом: takeStage* обнуляет накопители,
        // поэтому пропущенная фаза копила бы данные до следующего окна и врала.
        val executor = threadManager.executor
        for (phase in 0 until Phase.COUNT) {
            stats.stageBusyNanos[phase] = executor.takeStageBusyNanos(phase)
            stats.stageWallNanos[phase] = executor.takeStageWallNanos(phase)
        }

        // Все живые связи обходятся по аренам организмов, поэтому "обработано" и "живо" —
        // теперь одно и то же число. Поле оставлено, чтобы не ломать формат CSV.
        stats.linksProcessed = linkEntity.aliveList.size
    }

    /**
     * Живые количества — каждый тик, а не только на закрытии окна профайлера.
     *
     * Стоят три чтения size, на фоне тика это ничто, зато уровень видит актуальное число:
     * раньше между мирами здесь оставался объём прошлого мира, и второй запуск уровня
     * срабатывал на тике 0.
     *
     * По aliveList, а не по lastId.
     *
     * Раньше считалось как lastId - deadStack.size + 1, и это работало, пока индексы
     * выдавались подряд. С аренами lastId сдвигается за конец КАЖДОЙ брони сразу при
     * рождении организма (Entity.reserveRange), задолго до того, как тело её заполнит,
     * поэтому формула начала возвращать зарезервированную ёмкость вместо числа живых.
     * На замере это выглядело как 11655 клеток и 31194 связи при реальных 8523 и 23553,
     * то есть все производные метрики "на клетку" врали в полтора раза.
     */
    private fun updateLiveCounts() {
        worldStats.cells = cellEntity.aliveList.size
        worldStats.particles = particleEntity.aliveList.size
        worldStats.links = linkEntity.aliveList.size
    }

    /** Текущий поток — поток симуляции: только в нём исполняется Lua уровня. */
    fun isSimulationThread(): Boolean = Thread.currentThread() === simulationThread

    fun processParticleCollision() {
        threadManager.runChunkStage(isOdd = true, stageId = Phase.COLLIDE) { start, end, threadId ->
            particlePhysicsSystem.processGridRangePhysics(start, end, threadId)
        }
        threadManager.runChunkStage(isOdd = false, stageId = Phase.COLLIDE) { start, end, threadId ->
            particlePhysicsSystem.processGridRangePhysics(start, end, threadId)
        }
    }

    fun closeWorld() {
        stopUpdateThread()
        betweenTicks {
            completedTickObserver = null
            val tick = simulationData.tickCounter
            if (BugReplay.isActive) BugReplay.onWorldStopped(SessionJournal.epoch, tick)
            else SessionJournal.recordSim(CommandSource.SYSTEM, WorldStopped, SessionJournal.epoch, tick)
            dispose()
        }
    }

    private fun stopUpdateThread() {
        threadManager.stopSimulationLoop()

        simulationThread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(1000)
            } catch (e: InterruptedException) {
                e.printStackTrace()
            }
        }
    }

    override fun dispose() {
        gridManager.clearAll()
        entityList.forEach { it.clear() }
        // Пустой мир не должен отдавать уровню объём прошлого: следующий уровень
        // спрашивает world("cells") ещё до первого тика, в startSession.
        updateLiveCounts()
        simulationData.clear()
        worldCommandsManager.dispose()
        worldPhysics.reset()
        renderBufferManager.playerMarks?.clear()
    }

    private fun restartSim() {
        dispose()
        simulationData.isRestart = false
        worldTerrainManager.initWorld(
            gridWidth = DISimulationContainer.gridWidth,
            gridHeight = DISimulationContainer.gridHeight
        )
        startSession()
    }

    /**
     * Начало сессии в только что построенном мире: новая эпоха журнала и новый seed для
     * случайностей команд игрока. При повторе бага seed берётся из записи.
     */
    private fun startSession() {
        // Правила уровня — с чистого листа: HUD предыдущего уровня не должен переехать
        // в этот, даже если у этого уровня нет lua (тогда run() не зовётся).
        DIGameGlobalContainer.luaEnv.env.rules.reset()
        // Команды прошлого мира (в том числе SPAWN_ORGANISM уровня) не должны переехать
        // в новый: буфер общий, а dispose() его не чистит.
        worldCommandsManager.worldCommandLastBuffer.clear()
        // Уровень по умолчанию тело не двигает; скрипт снимает запрет setMovable(true).
        // Именно здесь, а не в applyLevel: рестарт пересобирает мир и снова зовёт скрипт,
        // и разрешение от прошлого захода не должно переехать в новый.
        simulationData.isMovable = !simulationData.isLevel
        val epoch = SessionJournal.beginSimEpoch()
        val seed = (if (BugReplay.isActive) BugReplay.sessionSeed(epoch) else null)
            // RandomXS128 сам перемешивает seed, так что близкие значения nanoTime не страшны.
            ?: System.nanoTime()
        resetSessionInput(seed)
        // Тело скрипта здесь не запускается — см. stepLevelScript.
        spawnScriptedOrganisms()
        SessionJournal.recordSim(CommandSource.SYSTEM, SessionStarted(seed), epoch, simulationData.tickCounter)
    }

    /**
     * Скрипт уровня в тике. Тело скрипта (вступительные popup, цель, setMovable) идёт не в
     * startSession, а в начале тика [LEVEL_SCRIPT_START_TICK]: к этому моменту тик 0 уже
     * применил организмы уровня и отдал кадр рендеру, и игрок читает вступление, видя
     * рельеф и организмы. Раньше popup в теле скрипта держал поток ещё до первого тика,
     * и до закрытия всех окон экран был пустым.
     *
     * Детерминизм: тик старта — константа, тик 0 скрипта не трогает (генератор уровня с
     * сидом сессии до старта скрипта никто не тратит), поэтому повтор .bug идёт тем же путём.
     */
    private fun stepLevelScript() {
        val tick = simulationData.tickCounter
        if (tick < LEVEL_SCRIPT_START_TICK) return
        // Сид генератора уровня — уже из resetSessionInput этой сессии.
        if (tick == LEVEL_SCRIPT_START_TICK) DIGameGlobalContainer.luaEnv.run()
        DIGameGlobalContainer.luaEnv.tick()
    }

    /**
     * Организмы, которые уровень ставит сам.
     *
     * Команды идут через worldCommandLastBuffer и применяются в конце первого тика, как
     * и остальные SPAWN_ORGANISM. В LevelInfo лежат только имя генома, точка и угол —
     * никакой случайности и никаких ссылок на живые объекты, поэтому повтор .bug ставит
     * ровно тот же организм в ту же точку.
     */
    private fun spawnScriptedOrganisms() {
        // level — lateinit: в обычном мире (не уровне) его никто не инициализирует,
        // поэтому сначала проверяем флаг, а уже потом читаем поле.
        if (!simulationData.isLevel) return
        val level = simulationData.level
        if (level.scriptedOrganisms.isEmpty()) return
        val zygote = cellEntity.cellList.filterIsInstance<Zygote>().singleOrNull() ?: return
        val catalog = GenomeCatalog.all()
        for (organism in level.scriptedOrganisms) {
            val catalogIndex = catalog.indexOf(organism.genomeName)
            // Обычный путь — индекс из GenomeCatalog совпадает с GenomeManager. Если мир
            // запущен с одним выбранным геномом (genomeName != null), список короче;
            // тогда ищем тот же геном по имени, а не роняем уровень.
            val genomeIndex = if (catalogIndex in genomeManager.genomes.indices) {
                catalogIndex
            } else {
                val displayName = GenomeCatalog.displayName(organism.genomeName)
                genomeManager.genomes.indexOfFirst { it.name == displayName }
            }
            if (genomeIndex < 0) {
                Gdx.app?.error("Level", "не найден геном скриптового организма '${organism.genomeName}'")
                continue
            }
            val radians = StrictMath.toRadians(organism.angleDegrees.toDouble())
            worldCommandsManager.worldCommandLastBuffer.push(
                type = WorldCommandType.SPAWN_ORGANISM,
                ints = intArrayOf(genomeIndex, zygote.defaultColor.toIntBits(), 1),
                floats = floatArrayOf(
                    organism.x,
                    organism.y,
                    PARTICLE_MAX_RADIUS,
                    StrictMath.cos(radians).toFloat(),
                    StrictMath.sin(radians).toFloat(),
                    1f,
                    0f
                )
            )
        }
    }

    private fun resetSessionInput(seed: Long) {
        userCommandManager.startSession(seed)
        debugRandom.setSeed(seed xor DEBUG_RANDOM_SALT)
        // Скрипт уровня берёт random() отсюда: повтор .bug подставит тот же сид.
        DIGameGlobalContainer.luaEnv.env.rules.seed(seed)
        simulationData.controllerKeys.fill(false)
        simulationData.stressKillEvery = 0
        simulationData.stressFlingEvery = 0
        simulationData.stressSpawnEvery = 0
        simulationData.debugNoTailThrust = false
        simulationData.debugNoDeepKill = false
        lastControllerKeysMask = 0
    }

    /**
     * Для замера на снимке (PerfCheck): хэш мира без ввода игрока на заданном тике, кратном STATE_HASH_PERIOD. Тик
     * задаётся на паузе, значение читается после него: разное число воркеров сверяется по нему.
     */
    @Volatile var hashWatchTick = -1
    @Volatile var hashWatchReport = ""

    /**
     * Хэш состояния мира — в журнал, а при повторе сверка с записанным. Первое
     * несовпадение — первый тик, где повтор разошёлся с игрой.
     */
    private fun hashState() {
        val tick = simulationData.tickCounter
        val state = StateHash.compute(
            entities = entityList,
            // Выбранного генома (currentGenomeIndex) здесь нет намеренно. Это выбор в интерфейсе:
            // его пишет поток рендера (SimulationIntent.SelectGenome), когда игрок нажал кнопку, —
            // то есть в любой момент тика. Тик UI-команды в журнале читается «на лету», и при
            // повторе она подаётся уже между тиками: у игрока выбор успел попасть в хэш тика N,
            // при повторе — только в хэш N+1 (bugReplayCheck: «эпоха 1, тик 1: разошлись
            // SimulationData», а при другой нагрузке машины — нет). На мир выбор влияет только
            // через касание «посадить организм», а его индекс генома UserCommandManager.resolve
            // фиксирует в самой команде журнала — этим мир и проверен.
            simulation = { h ->
                var x = Fnv.word(h, simulationData.tickCounter)
                x = Fnv.word(x, java.lang.Float.floatToRawIntBits(simulationData.timeSimulation))
                x = Fnv.word(x, simulationData.selectedCellIndex)
                x = Fnv.word(x, simulationData.stressKillEvery)
                x = Fnv.word(x, simulationData.stressFlingEvery)
                x = Fnv.word(x, simulationData.stressSpawnEvery)
                x = Fnv.word(x, if (simulationData.debugNoTailThrust) 1 else 0)
                x = Fnv.word(x, if (simulationData.debugNoDeepKill) 1 else 0)
                // Уровень (PR 38): по этим организмам считается финиш. Только в уровне — в
                // обычном мире они ни на что не влияют, и его хэш остаётся побитово прежним:
                // .bug обычных миров со сборок до PR сверяются как раньше.
                if (simulationData.isLevel) {
                    x = Fnv.word(x, simulationData.lastPlacedOrganIndex)
                    val scripted = simulationData.scriptedOrganIndices
                    x = Fnv.word(x, scripted.size)
                    for (i in 0 until scripted.size) x = Fnv.word(x, scripted.getInt(i))
                }
                worldRules.hash(x)
            },
            input = userCommandManager::hashInput,
            grid = gridManager::hashOrder,
            physics = worldPhysics::hash,
            // Части хэша независимы — по воркерам. Замер 10.11, 97k клеток: хэш раз в 60 тиков шёл
            // ~140 мс в одном потоке (рывок каждые две секунды, 2.8% главного потока в среднем).
            parallel = { n, job -> threadManager.executor.runChunks(n, Phase.WORLD_CMD, ParallelExecutor.ChunkJob { k, _ -> job(k) }) }
        )
        // Генератор команд игрока (часть PlayerInput) в каждом запуске с новым сидом: на мир без команд он не влияет.
        if (tick == hashWatchTick) hashWatchReport = "%016x".format(stateHashNames.indices.filter { stateHashNames[it] != "PlayerInput" }.fold(0L) { h, k -> Fnv.long(h, state.parts[k]) })
        if (BugReplay.isActive) {
            BugReplay.checkStateHash(SessionJournal.epoch, tick, state, stateHashNames)
        } else {
            SessionJournal.recordSim(
                CommandSource.SYSTEM,
                StateHashed(state.hash, StateHash.VERSION, state.parts.toList()),
                SessionJournal.epoch,
                tick
            )
        }
    }

    /** Имена частей хэша мира — для сообщения, что именно разошлось. */
    private val stateHashNames by lazy { StateHash.partNames(entityList) }

    /**
     * Мир записан в слот [slot]. Зовётся из сохранения между тиками (под тем же локом),
     * поэтому номер тика здесь точный.
     */
    override fun onWorldSaved(slot: String) {
        if (BugReplay.isActive) {
            BugReplay.onWorldSaveFinished(slot, simulationData.tickCounter)
        } else {
            SessionJournal.recordSim(
                CommandSource.SYSTEM, WorldSaveCommitted(slot), SessionJournal.epoch, simulationData.tickCounter
            )
        }
    }

    private var lastControllerKeysMask = 0

    /**
     * Клавиши контроллера на этот тик. Поток рендера пишет controllerKeyTouched когда
     * угодно, поэтому симуляция читает не его, а снимок, сделанный здесь, в однопоточном
     * начале тика. Снимок пишется в журнал (только при изменении), а при повторе бага
     * подменяется записанным.
     */
    private fun latchControllerKeys() {
        val epoch = SessionJournal.epoch
        val tick = simulationData.tickCounter
        val mask = if (BugReplay.isActive) {
            BugReplay.keysAt(epoch, tick) ?: lastControllerKeysMask
        } else {
            val input = simulationData.controllerKeyTouched
            var live = 0
            for (i in input.indices) if (input[i]) live = live or (1 shl i)
            live
        }
        if (mask != lastControllerKeysMask) {
            lastControllerKeysMask = mask
            SessionJournal.recordSim(CommandSource.SYSTEM, ControllerKeys(mask), epoch, tick)
        }
        val keys = simulationData.controllerKeys
        for (i in keys.indices) keys[i] = mask and (1 shl i) != 0

    }

    /** Чем считалась физика мира до этого тика в этой сессии (null — сессия только началась: выбор пишется в журнал). */
    private var lastPhysicsGpu: Boolean? = null
    private var physicsEpoch = -1

    /**
     * Физика мира на этот тик — на видеокарте или на процессоре, в однопоточном начале тика, как клавиши контроллера. С
     * вариантом Б событий посреди тика (CUDA_PORT.md) биты мира на карте и на процессоре расходятся, поэтому выбор — часть
     * повтора: он пишется в журнал при смене и в первом тике сессии (PhysicsDeviceUsed), а при повторе берётся оттуда, а не
     * из настроек игрока (их повтор не читает). Записано то, чем мир считался на деле: карта могла не завестись.
     */
    private fun latchPhysicsDevice() {
        val epoch = SessionJournal.epoch
        val tick = simulationData.tickCounter
        if (epoch != physicsEpoch) { physicsEpoch = epoch; lastPhysicsGpu = null }
        // Повтор: как в записи; ключ разработчика -Dgenomeia.gpuPhysics — сильнее записи (повтор на другом намеренно).
        val recorded = if (BugReplay.isActive) BugReplay.gpuPhysicsAt(epoch, tick) else null
        val want = if (BugReplay.isActive) PhysicsDevice.forcedChoice ?: recorded ?: (lastPhysicsGpu ?: false)
                   else PhysicsDevice.wanted
        val used = worldPhysics.chooseDevice(want)
        if (recorded != null && used != recorded) BugReplay.noteDevice(recorded, used)
        if (used != lastPhysicsGpu) {
            lastPhysicsGpu = used
            SessionJournal.recordSim(CommandSource.SYSTEM, PhysicsDeviceUsed(used), epoch, tick)
        }
    }

    fun initMap() {
        worldTerrainManager.initWorld(
            gridWidth = DISimulationContainer.gridWidth,
            gridHeight = DISimulationContainer.gridHeight
        )
    }

    companion object {
        const val DELTA_SIM_TICK_TIME = 0.016666666f

        /** Тик, в начале которого запускается тело скрипта уровня (см. stepLevelScript). */
        const val LEVEL_SCRIPT_START_TICK = 1

        /** Чтобы сид стресс-теста не совпадал с сидом команд игрока. */
        private const val DEBUG_RANDOM_SALT = 0x5DEECE66DL

        /**
         * Хэш состояния мира — раз в столько тиков (раз в секунду при 60 тиках/с).
         * -Dgenomeia.stateHashPeriod=1 — каждый тик: так находится первый тик, где повтор
         * разошёлся. Запись и повтор должны идти с одним и тем же значением.
         */
        const val DEBUG_VERIFY_PERIOD = 30
        val STATE_HASH_PERIOD = System.getProperty("genomeia.stateHashPeriod")?.toIntOrNull()?.coerceAtLeast(1) ?: 60

        /** Сколько спать, пока повтор держит мир на тике. */
        private const val HOLD_SLEEP_MS = 2L

        /** Скорость броска отладочного стресса: HALF_CHUNK_HEIGHT клеток мира за тик (x += vx · 7.5). */
        private const val FLING_SPEED = DISimulationContainer.HALF_CHUNK_HEIGHT / 7.5f

    }

    /**
     * Счётчики мира. Живые количества (cells/particles/links) свежие на каждом тике
     * (updateLiveCounts) — по ним уровень решает победу; остальное — за окно профайлера.
     */
    fun getStats(): WorldStats = worldStats
}
