package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.PhysicsWorld
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * МНОГО НЕЗАВИСИМЫХ МИРОВ НА КАРТЕ ЗА ОДИН ЗАПУСК (этап 4, docs/CUDA_PORT.md): существа ночного генетического отбора — каждое
 * в своём мире физики. У каждого мира своё устройство тика ([CudaTickDevice]: свой модуль ядер — свои постоянные карты,
 * свои массивы и граф тика на своём потоке CUDA), а тики миров идут одновременно: каждый мир шагает в своём потоке
 * процессора, и карта считает графы разных миров вперемешку. Биты каждого мира — как у этого же мира в одиночку на
 * Kotlin: миры ничего не делят, кроме контекста CUDA.
 *
 * У каждого мира свой постоянный поток процессора (контекст CUDA делается текущим один раз). Миры — без воркеров
 * (PhysicsWorld с workers = null): общий пул воркеров из нескольких потоков сразу не зовут. Тик, который устройство не
 * берёт (отказ, событие), считает Kotlin этого мира в его же потоке.
 */
class CudaWorlds(private val worlds: List<PhysicsWorld>) : AutoCloseable {
    private val devices = worlds.map { CudaTickDevice() }
    private val threads: List<ExecutorService> = worlds.indices.map { k ->
        Executors.newSingleThreadExecutor { r -> Thread(r, "cuda-world-$k").apply { isDaemon = true } }
    }

    init {
        for (k in worlds.indices) {
            require(worlds[k].workers == null) { "мир $k с воркерами: у миров отбора их нет (общий пул из многих потоков)" }
            worlds[k].tickDevice = devices[k]
        }
    }

    /** Тик всех миров разом: [step] мира k — его входы и шаг (StandWorld.step или PhysicsWorld.step), в потоке мира. */
    fun step(step: (Int) -> Unit) {
        val futures = ArrayList<Future<*>>(worlds.size)
        for (k in worlds.indices) futures.add(threads[k].submit { step(k) })
        for (f in futures) f.get()
    }

    /**
     * Свободный ход: каждый мир в своём потоке делает [ticks] тиков подряд ([step] мира k с номером тика), не дожидаясь
     * других; возврат — когда закончат все. Так шагает отбор: событие держит только свой мир (биты те же — миры ничего
     * не делят).
     */
    fun runEach(ticks: Int, step: (Int, Int) -> Unit) {
        val futures = ArrayList<Future<*>>(worlds.size)
        for (k in worlds.indices) futures.add(threads[k].submit { for (t in 0 until ticks) step(k, t) })
        for (f in futures) f.get()
    }

    /** Тик всех миров по одному: мир k шагает в своём потоке, следующий — после него (для замера: биты те же). */
    fun stepOneByOne(step: (Int) -> Unit) {
        for (k in worlds.indices) threads[k].submit { step(k) }.get()
    }

    /** Счётчики устройства мира [k]. */
    fun report(k: Int): String = devices[k].report()

    /** Устройство мира [k] (счётчики и время по частям). */
    fun device(k: Int): CudaTickDevice = devices[k]

    /** Тиков на карте у всех миров вместе. */
    val deviceTicks: Long get() = devices.sumOf { it.deviceTicks }

    override fun close() {
        // Устройство закрывается в потоке своего мира: там его контекст текущий.
        for (k in worlds.indices) threads[k].submit { worlds[k].tickDevice = null; devices[k].close() }.get()
        for (t in threads) t.shutdown()
    }
}
