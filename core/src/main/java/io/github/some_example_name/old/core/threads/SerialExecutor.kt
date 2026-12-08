package io.github.some_example_name.old.core.threads

import io.github.some_example_name.old.core.PROFILE_UTILIZATION
import io.github.some_example_name.old.systems.simulation.Phase

/**
 * Все куски стадии — в вызывающем потоке, по порядку. Исполнитель там, где потоков нет
 * (веб) или они не подключены (тесты :core), и тот же путь, что у ParallelExecutor с одним
 * воркером: цикл без курсора и барьера.
 *
 * Мир от этого не меняется (см. договор [StageExecutor]): порядок кусков влияет только на то,
 * какой воркер что взял, а у одного потока воркер всегда 0.
 */
class SerialExecutor : StageExecutor {
    override val workerCount: Int get() = 1

    private var stopped = false
    override val isShutdown: Boolean get() = stopped

    /** Время в фазе; у одного потока занятость и стенные часы совпадают. */
    private val stageNanos = if (PROFILE_UTILIZATION) LongArray(Phase.COUNT) else LongArray(0)
    private val stageBusyNanos = if (PROFILE_UTILIZATION) LongArray(Phase.COUNT) else LongArray(0)

    override fun runChunks(chunkCount: Int, stageId: Int, job: StageJob) {
        if (chunkCount <= 0) return
        if (!PROFILE_UTILIZATION) {
            for (i in 0 until chunkCount) job.run(i, 0)
            return
        }
        val start = System.nanoTime()
        for (i in 0 until chunkCount) job.run(i, 0)
        if (stageId in 0 until Phase.COUNT) {
            val elapsed = System.nanoTime() - start
            stageNanos[stageId] += elapsed
            stageBusyNanos[stageId] += elapsed
        }
    }

    override fun setBackground(value: Boolean) {}

    override fun takeStageBusyNanos(stageId: Int): Long {
        if (!PROFILE_UTILIZATION || stageId !in 0 until Phase.COUNT) return 0L
        val total = stageBusyNanos[stageId]
        stageBusyNanos[stageId] = 0
        return total
    }

    override fun takeStageWallNanos(stageId: Int): Long {
        if (!PROFILE_UTILIZATION || stageId !in 0 until Phase.COUNT) return 0L
        val total = stageNanos[stageId]
        stageNanos[stageId] = 0
        return total
    }

    override fun shutdown() {
        stopped = true
    }
}
