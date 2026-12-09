package io.github.some_example_name.threads

import io.github.some_example_name.old.core.threads.Threading
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Подключает многопоточность игры: пул воркеров стадий, поток симуляции с замком тика и
 * межпоточную очередь команд игрока (см. Threading в :core).
 *
 * Звать в лаунчере платформы ДО создания MyGame: контейнер симуляции берёт пул при первом
 * обращении. Веб (TeaVM) этот модуль не подключает вовсе и остаётся в одном потоке.
 */
object Threads {
    fun install() {
        Threading.executorFactory = { workers -> ParallelExecutor(workers) }
        Threading.loopFactory = { simulationData -> ThreadedSimulationLoop(simulationData) }
        Threading.queueFactory = object : Threading.QueueFactory {
            override fun <T> create(): Queue<T> = ConcurrentLinkedQueue()
        }
        Threading.installedBy = "threads"
        // Свободная куча для оценок вида (PlatformTuning.microscopeFits): в :core нельзя — у TeaVM нет maxMemory.
        io.github.some_example_name.old.core.PlatformTuning.freeHeapBytes = {
            val r = Runtime.getRuntime()
            r.maxMemory() - (r.totalMemory() - r.freeMemory())
        }
    }
}
