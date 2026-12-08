package io.github.some_example_name.old.core.threads

import io.github.some_example_name.old.systems.simulation.SimulationData
import java.util.ArrayDeque
import java.util.Queue

/**
 * Многопоточность игры подключается снаружи :core.
 *
 * ПОЧЕМУ ТАК
 * ----------
 * :core собирается ещё и в браузер (TeaVM), а там нет потоков, атомарных массивов, LockSupport
 * и ReentrantLock: сборка веба падала на первом их упоминании, даже если код до них не
 * доходил. Поэтому всё, что держит потоки, — пул воркеров, поток симуляции с замком тика,
 * очередь команд между потоками — живёт в модуле :threads, а :core знает только договоры
 * ([StageExecutor], [SimulationLoop]) и их однопоточные версии.
 *
 * Лаунчер ПК, Android и iOS зовёт `Threads.install()` из :threads ДО создания MyGame
 * (контейнер симуляции берёт пул при первом обращении). Веб не зовёт ничего и остаётся в
 * одном потоке. Мир от выбора не зависит — см. договор [StageExecutor].
 *
 * Забытый install на ПК не ломает мир, а только замедляет: всё идёт в одном потоке. Проверки
 * с -Pworkers тогда сверяли бы один поток с одним, поэтому ThreadManager пишет в лог, когда
 * воркеров просили больше, чем умеет исполнитель.
 */
object Threading {

    /** Кто подключил многопоточность; null — никто, всё в одном потоке. Для лога и проверок. */
    var installedBy: String? = null

    /** Пул стадий на [workers] воркеров. */
    var executorFactory: (workers: Int) -> StageExecutor = { SerialExecutor() }

    /** Цикл тиков мира. */
    var loopFactory: (SimulationData) -> SimulationLoop = { FrameSimulationLoop(it) }

    /** Очередь, куда поток рендера кладёт, а поток симуляции забирает (команды игрока). */
    var queueFactory: QueueFactory = QueueFactory.SINGLE_THREAD

    fun newExecutor(workers: Int): StageExecutor = executorFactory(workers)

    fun newLoop(simulationData: SimulationData): SimulationLoop = loopFactory(simulationData)

    fun <T> newQueue(): Queue<T> = queueFactory.create()

    interface QueueFactory {
        fun <T> create(): Queue<T>

        companion object {
            /** Один поток кладёт и забирает: ArrayDeque, без атомиков. */
            val SINGLE_THREAD = object : QueueFactory {
                override fun <T> create(): Queue<T> = ArrayDeque()
            }
        }
    }
}
