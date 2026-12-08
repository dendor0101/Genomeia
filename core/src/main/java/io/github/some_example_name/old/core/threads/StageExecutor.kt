package io.github.some_example_name.old.core.threads

/**
 * Единица работы стадии: [chunkIndex] — номер куска, [workerId] — кто его взял (0 — поток,
 * который вызвал стадию). Не Runnable: нужны оба номера, а объект на кусок — ровно то, от
 * чего ушёл пул воркеров (см. ParallelExecutor в модуле :threads).
 */
fun interface StageJob {
    fun run(chunkIndex: Int, workerId: Int)
}

/**
 * Исполнитель параллельных стадий тика.
 *
 * ЗАЧЕМ ИНТЕРФЕЙС
 * ---------------
 * Пул на постоянных потоках со спин-барьером (ParallelExecutor) живёт в модуле :threads: в
 * браузере нет ни потоков, ни AtomicIntegerArray, ни LockSupport, и сборка TeaVM падала на
 * первом же упоминании. В :core остаются только этот договор и [SerialExecutor]; пул
 * подключает лаунчер платформы через [Threading].
 *
 * ДОГОВОР
 * -------
 * [runChunks] возвращается, когда выполнены все [chunkCount] кусков, и все записи кусков
 * видны вызывающему. Какой воркер взял какой кусок, на мир не влияет: стадии пишут только в
 * свои данные, а команды мира упорядочивает WorkOrder. Поэтому один поток считает побитово
 * то же, что восемь (это и сверяет `bugReplayCheck -Pworkers=N`).
 *
 * Вызов стадии — интерфейсный, но их десятки за тик, а не миллионы: на цене тика не видно.
 */
interface StageExecutor {
    /** Сколько воркеров разбирают куски; по нему ThreadManager раскладывает работу. */
    val workerCount: Int

    /** Остановлен через [shutdown]; ThreadManager.ensureStarted тогда заводит новый. */
    val isShutdown: Boolean

    /** Выполнить куски 0 until [chunkCount] и вернуться, когда сделаны все. */
    fun runChunks(chunkCount: Int, stageId: Int, job: StageJob)

    /** Приложение свёрнуто: воркерам можно спать дольше. */
    fun setBackground(value: Boolean)

    /** Сумма времени работы воркеров в фазе за окно профайлера, с обнулением. */
    fun takeStageBusyNanos(stageId: Int): Long

    /** Время фазы по стенным часам за окно профайлера, с обнулением. */
    fun takeStageWallNanos(stageId: Int): Long

    fun shutdown()
}
