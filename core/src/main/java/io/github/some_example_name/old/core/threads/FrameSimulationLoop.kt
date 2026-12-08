package io.github.some_example_name.old.core.threads

import io.github.some_example_name.old.systems.simulation.SimulationData

/**
 * Тики в кадре рендера, без своего потока: так мир живёт в браузере (TeaVM), где потоков нет.
 *
 * Расписание то же, что у потока симуляции на ПК (ThreadedSimulationLoop.runUpdateLoop): у
 * каждого тика своё время nextTickAt += длина тика, отставание больше [MAX_DEBT_NANOS]
 * прощается, на паузе долг не копится. Отличие одно: спать нельзя — кадр браузера должен
 * вернуться, иначе страница не рисуется и не получает ввод. Поэтому кадр считает тики, которым
 * пришло время, но не дольше [FRAME_BUDGET_NANOS]; на максимальной скорости — сколько
 * влезет в этот же бюджет. Если тик дороже своего интервала, мир просто идёт медленнее
 * targetUPS, как и на слабом ПК.
 *
 * Время решает только, СКОЛЬКО тиков пройдёт за кадр, а не что в них случится: команды игрока
 * пишутся в журнал с номером тика, на котором применились (см. UserCommandManager), и повтор
 * кладёт их на те же тики.
 *
 * Замок тика не нужен: всё идёт в одном потоке, и между тиками мир стоит сам.
 */
class FrameSimulationLoop(private val simulationData: SimulationData) : SimulationLoop {

    override var isRunning = false
        private set

    private var tick: (() -> Boolean)? = null

    /** Окно уровня ждёт игрока (см. [waitForPlayer]); null — не ждёт. */
    private var waiting: (() -> Boolean)? = null

    private var nextTickAt = 0L
    private var lastTargetUPS = 0
    private var tickNanos = 0L
    private var updatesThisSecond = 0
    private var lastUpsTime = 0L

    /** Идёт тик или начало сессии: только тогда скрипт уровня может попросить подождать. */
    private var inTick = false

    override fun start(onStart: () -> Unit, tick: () -> Boolean) {
        if (isRunning) return
        isRunning = true
        waiting = null
        val now = System.nanoTime()
        lastTargetUPS = simulationData.targetUPS
        tickNanos = NANOS_PER_SECOND / lastTargetUPS
        nextTickAt = now
        lastUpsTime = now
        updatesThisSecond = 0
        inTick = true
        try {
            onStart()
        } finally {
            inTick = false
        }
        this.tick = tick
    }

    override fun stop() {
        isRunning = false
        tick = null
        waiting = null
    }

    override fun <T> exclusive(block: () -> T): T = block()

    override fun waitForPlayer(waiting: () -> Boolean) {
        // Как у потока: ждёт только тот, кто идёт внутри тика. Вызов вне тика (экран до
        // старта мира) ничего не держит.
        if (inTick && waiting()) this.waiting = waiting
    }

    override fun wakeWaiters() {}

    override fun frame() {
        val tick = tick ?: return
        val frameStart = System.nanoTime()

        val held = waiting
        if (held != null) {
            if (held()) {
                // Ожидание игрока — не долг: после него с чистого листа, как после паузы.
                // UPS при этом не пересчитывается — как у потока, который стоит в ожидании.
                nextTickAt = frameStart
                return
            }
            waiting = null
        }

        if (!simulationData.isPlay) {
            nextTickAt = frameStart
            return
        }

        if (!simulationData.maxSpeed && lastTargetUPS != simulationData.targetUPS) {
            lastTargetUPS = simulationData.targetUPS
            tickNanos = NANOS_PER_SECOND / lastTargetUPS
            nextTickAt = frameStart
        }

        while (isRunning && simulationData.isPlay && waiting == null) {
            val now = System.nanoTime()
            if (now - frameStart >= FRAME_BUDGET_NANOS) break
            if (simulationData.maxSpeed) {
                if (!runTick(tick)) break
                nextTickAt = System.nanoTime()
            } else {
                if (nextTickAt - now > 0L) break
                if (!runTick(tick)) break
                nextTickAt += tickNanos
                if (now - nextTickAt > MAX_DEBT_NANOS) nextTickAt = now
            }
        }
        countUps(System.nanoTime())
    }

    /** false — тика не было (повтор держит мир): до следующего кадра. */
    private fun runTick(tick: () -> Boolean): Boolean {
        inTick = true
        val ran = try {
            tick()
        } finally {
            inTick = false
        }
        if (ran) updatesThisSecond++
        return ran
    }

    private fun countUps(now: Long) {
        if (now - lastUpsTime >= NANOS_PER_SECOND) {
            simulationData.ups = updatesThisSecond
            updatesThisSecond = 0
            lastUpsTime = now
        }
    }

    companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L

        /** Сколько отставания ещё догоняем; больше — прощаем. Как у потока симуляции. */
        const val MAX_DEBT_NANOS = 250_000_000L

        /**
         * Сколько тиков может занять кадр. 14 мс из 16.7 кадра в 60 Гц: остаток — рендеру и
         * вводу. Хотя бы один тик за кадр, которому пришло время, идёт всегда, даже дорогой.
         */
        const val FRAME_BUDGET_NANOS = 14_000_000L
    }
}
