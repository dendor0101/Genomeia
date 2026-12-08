package io.github.some_example_name.threads

import io.github.some_example_name.old.core.PlatformTuning
import io.github.some_example_name.old.core.threads.SimulationLoop
import io.github.some_example_name.old.systems.simulation.SimulationData
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Тики мира в своём потоке «Simulation-Main-Thread» — так игра идёт на ПК, Android и iOS.
 * Перенесено из :core (SimulationSystem.startThread, ThreadManager.runUpdateLoop) без
 * изменений поведения: в :core остался только договор [SimulationLoop], чтобы его можно было
 * собрать в браузер, где потоков нет.
 */
class ThreadedSimulationLoop(private val simulationData: SimulationData) : SimulationLoop {

    @Volatile
    override var isRunning = false
        private set

    private var thread: Thread? = null

    /**
     * Тик целиком выполняется под этим локом, см. [exclusive].
     *
     * Честный: на максимальной скорости поток симуляции отпускает лок и тут же берёт снова,
     * и нечестный лок мог бы раз за разом доставаться ему, а не ждущему сохранению.
     */
    private val tickLock = ReentrantLock(true)

    /** Монитор ожидания игрока ([waitForPlayer] / [wakeWaiters]). */
    private val waitMonitor = Object()

    override fun start(onStart: () -> Unit, tick: () -> Boolean) {
        if (isRunning) return
        isRunning = true

        // Поток симуляции — это воркер 0, он разбирает чанки наравне с остальными,
        // поэтому получает ровно тот же приоритет. Разъехавшиеся приоритеты на
        // спин-барьере дороже, чем низкий приоритет у всех сразу.
        val thread = Thread {
            PlatformTuning.onWorkerThreadStart(0)
            onStart()
            runUpdateLoop(tick)
        }.apply {
            isDaemon = true
            name = "Simulation-Main-Thread"
        }
        // Поле — до старта: скрипт уровня в onStart уже спрашивает, свой ли это поток
        // (waitForPlayer), а запись до Thread.start потоку видна.
        this.thread = thread
        thread.start()
    }

    override fun stop() {
        isRunning = false
        thread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(1000)
            } catch (e: InterruptedException) {
                e.printStackTrace()
            }
        }
    }

    override fun <T> exclusive(block: () -> T): T = tickLock.withLock(block)

    /**
     * Подождать, отпустив лок тика: окно уровня (Lua popup) держит поток симуляции, пока
     * игрок его не закроет. Ждёт только сам поток симуляции — вызов из другого потока
     * (экран до старта мира) ничего не держит.
     *
     * Слайс ожидания, а не вечное wait(): экран могут закрыть кнопкой «назад», тогда [stop]
     * прерывает поток. Флаг прерывания оставляем стоять: после него ждать уже некого.
     *
     * Условие проверяется под [waitMonitor], а [wakeWaiters] будит под ним же, поэтому
     * пробуждение между проверкой и wait() не теряется.
     */
    override fun waitForPlayer(waiting: () -> Boolean) {
        if (Thread.currentThread() !== thread) return
        val held = if (tickLock.isHeldByCurrentThread) tickLock.holdCount else 0
        repeat(held) { tickLock.unlock() }
        try {
            synchronized(waitMonitor) {
                while (waiting()) {
                    if (Thread.currentThread().isInterrupted) return
                    try {
                        waitMonitor.wait(PLAYER_WAIT_SLICE_MS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        } finally {
            repeat(held) { tickLock.lock() }
        }
    }

    override fun wakeWaiters() {
        synchronized(waitMonitor) { waitMonitor.notifyAll() }
    }

    /** Тики идут в своём потоке, кадру делать нечего. */
    override fun frame() {}

    /**
     * Цикл тиков: на максимальной скорости — подряд, иначе — по расписанию [simulationData].targetUPS.
     *
     * ПОЧЕМУ ПО РАСПИСАНИЮ, А НЕ «СПАТЬ ОСТАТОК ТИКА»
     * ----------------------------------------------
     * Прежний цикл копил время в аккумуляторе и после каждого тика спал «длину тика минус
     * время его расчёта». Thread.sleep на Windows просыпается на 1–7 мс позже, это опоздание
     * оседало в аккумуляторе, и раз в несколько тиков цикл отдавал долг ДВУМЯ тиками
     * подряд — с разницей в доли миллисекунды. Замер 21.10 (PROFILE_INTERPOLATION, 144 Гц):
     * при 60 UPS рендер не видел 2–3 снимка в секунду, при 30 UPS промежуток между тиками
     * был ~40 мс вместо 33. Пропущенный снимок — это скачок тела на целый тик вперёд
     * поверх плавной интерполяции.
     *
     * Теперь у каждого тика своё время (nextTickAt += длина тика), и цикл спит до него.
     * После этого на том же замере: 30 UPS — ни одного пропуска, промежуток 32.5–36.5 мс.
     * Опоздание сна сдвигает только этот тик и не копится: следующий тик ждёт своего
     * времени, а не «полного тика после этого». Два тика подряд бывают только при
     * настоящем отставании симуляции; отставание больше [MAX_DEBT_NANOS] прощается, как
     * раньше прощалось всё сверх 0.25 с, — иначе после подвисания мир бы долго «догонял».
     *
     * Время на логику мира не влияет: меняется только, КОГДА идут тики, а не что в них
     * происходит.
     */
    private fun runUpdateLoop(tick: () -> Boolean) {
        // для UPS
        var updatesThisSecond = 0
        var lastUpsTime = System.nanoTime()

        // кэшируем последнее значение, чтобы реагировать на изменение на лету
        var lastTargetUPS = simulationData.targetUPS
        var tickNanos = NANOS_PER_SECOND / lastTargetUPS
        var nextTickAt = System.nanoTime()

        try {
            while (isRunning) {
                if (!simulationData.isPlay) {
                    try {
                        Thread.sleep(16)
                    } catch (_: InterruptedException) {
                        break
                    }
                    // После паузы — с чистого листа: пауза не долг, догонять её нельзя.
                    nextTickAt = System.nanoTime()
                    continue
                }

                // === Реакция на изменение targetUPS на лету ===
                if (!simulationData.maxSpeed && lastTargetUPS != simulationData.targetUPS) {
                    lastTargetUPS = simulationData.targetUPS
                    tickNanos = NANOS_PER_SECOND / lastTargetUPS
                    nextTickAt = System.nanoTime() // без резкого "взрыва" обновлений
                }

                if (simulationData.maxSpeed) {
                    runTick(tick)
                    updatesThisSecond++
                    nextTickAt = System.nanoTime()
                } else {
                    val now = System.nanoTime()
                    val wait = nextTickAt - now
                    if (wait <= 0L) {
                        runTick(tick)
                        updatesThisSecond++
                        nextTickAt += tickNanos
                        if (now - nextTickAt > MAX_DEBT_NANOS) nextTickAt = now
                    } else if (wait > SLEEP_MIN_NANOS) {
                        try {
                            Thread.sleep(wait / 1_000_000L, (wait % 1_000_000L).toInt())
                        } catch (_: InterruptedException) {
                            break
                        }
                    } else {
                        Thread.yield()   // совсем маленький остаток — просто уступаем CPU
                    }
                }

                // === UPS каждую секунду (реальное количество вызовов onUpdateTick) ===
                val now = System.nanoTime()
                if ((now - lastUpsTime) >= 1_000_000_000L) {
                    simulationData.ups = updatesThisSecond
                    updatesThisSecond = 0
                    lastUpsTime = now
                }
            }
        } catch (_: InterruptedException) {
            // выход // exit
        }
    }

    /**
     * Один тик. Повтор бага может держать мир на тике (tick вернул false) — тогда спим вне
     * лока, иначе само сохранение, которого ждёт повтор, не смогло бы его взять.
     */
    private fun runTick(tick: () -> Boolean) {
        if (tick()) return
        try {
            Thread.sleep(HOLD_SLEEP_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L

        /**
         * Сколько отставания от расписания тиков цикл ещё догоняет; больше — прощает (см.
         * runUpdateLoop). Столько же, сколько прежний цикл: он обрезал кадр до 0.25 с.
         */
        const val MAX_DEBT_NANOS = 250_000_000L

        /** Короче этого не спим, а уступаем процессор: сон на Windows грубее миллисекунды. */
        const val SLEEP_MIN_NANOS = 1_000_000L

        /** Сколько спать, пока повтор держит мир на тике. */
        private const val HOLD_SLEEP_MS = 2L

        /** Раз в столько миллисекунд ждущее окно проверяет, не закрыли ли экран. */
        private const val PLAYER_WAIT_SLICE_MS = 100L
    }
}
