package io.github.some_example_name.physics

/*
 * ТИК РЕШАТЕЛЯ НА ДРУГОМ УСТРОЙСТВЕ (опыт с CUDA, CUDA_PORT.md, этапы 3 и 5).
 *
 * [PhysicsWorld.tickDevice] берёт тик решателя (solveTick) целиком или отказывается — тогда тик считает Kotlin. Биты от
 * этого не меняются: устройство считает начало тика, подшаги и пластичность ровно как solveTick, а тик, в котором
 * случилось то, чего оно не умеет, — событие топологии (разрыв, раздавливание, гибель, пробой), кость у рамки мира,
 * порванная липучка, нехватка места, — отбрасывает. Такой тик Kotlin считает заново от того же состояния начала тика:
 * до принятия тика устройство мир не трогает. Отказ ещё до тика — по [deviceTickRefusal].
 *
 * Принятый тик устройство пишет в массивы мира ([deviceTickSink]), а процессор доделывает то, что solveTick делает вокруг
 * подшагов, — [finishDeviceTick]. Это повтор начала и конца solveTick: менять вместе с ним.
 *
 * Что пишет тик и что из этого нужно следующим тикам (а значит, приходит с устройства): положения, прошлые положения,
 * скорости, касание пола; длины и площади покоя (дорастание и пластичность), выдержки пластичности; множители клеток на
 * связях и треугольниках (плавность мышц), сжатие мышц-кластеров; состояние среды (положения начала тика, место начала
 * покоя и удаление от него, запас среды и суммы импульса организмов); давление касаний (его читает лопание в конце тика).
 * Широкая фаза касаний Kotlin после тиков устройства устарела: она перестраивается целиком при ближайшем подшаге Kotlin
 * (список пар — надмножество касающихся при любой истории привязок, итог касаний от неё не зависит — тот же довод, что у
 * островов; проверяет сверка «мир устройства рядом с миром Kotlin»).
 */

/** Устройство тика решателя: см. начало файла. */
interface TickDevice {
    /** Тик решателя мира [world] после его входов: true — посчитан и записан в мир, false — тик за Kotlin (мир не тронут). */
    fun tick(world: PhysicsWorld): Boolean

    /** Освободить устройство: мир больше не шагает им. */
    fun close() {}

    /** Счётчики устройства одной строкой (для отладки и проверок). */
    fun report(): String = ""
}

/** Устройство берёт тик. Иначе — причина отказа (номер в [DEVICE_REFUSALS]). */
const val DEVICE_TAKES = 0

/** Причины отказа устройства от тика по номерам [deviceTickRefusal] (для счётчиков и печати). */
val DEVICE_REFUSALS = arrayOf("берёт", "пустой мир", "спящие подвижные", "тяга мышью", "пересборка после разрывов",
    "раскол костей", "отладка решателя", "режим обхода", "дорастание")

/**
 * Почему устройство не может взять тик этого мира (после входов тика), или [DEVICE_TAKES].
 *  - Сон подвижных устройство пока не знает: спящие блоки оно бы считало, а Kotlin пропускает. Спящие неподвижные (стенка,
 *    рельеф — обратная масса 0 всегда) для него те же, что бодрствующие: блок из них ничего не двигает, скорость 0.
 *  - Дорастание: метки неуязвимости делящихся, мягкий старт касаний и цели дорастания меняются каждый тик
 *    (easeNewborn), а у устройства они с заливки.
 *  - Мышь, раскол костей и пересборка после разрывов — работа процессора в начале solveTick, редкая.
 */
fun BodyState.deviceTickRefusal(): Int = when {
    n == 0 -> 1
    sleep.asleepCount > 0 && movableAsleep() -> 2
    dragId >= 0 -> 3
    // Порванные связи ждут уплотнения (tearsPending) многие тики — это устройству не мешает: мёртвые связи у него в
    // выгрузке, а уплотнение — в конце тика у процессора. Мешает только непересобранный контур (refreshSurface).
    baked.dirtyCount != 0 -> 4
    boneDirtyN != 0 -> 5
    watchCell >= 0 || dbgContactHook != null || dbgSubstepHook != null -> 6
    // Устройство меняет направление обхода раз в подшаг: при одном проходе за подшаг это оба режима SWEEP_FLIP.
    (sweepFlip != 1 && sweepFlip != 2) || SOLVER_ITERS != 1 || CANCEL_INTERNAL_DRIFT || CONTACT_BEFORE_INTEGRATE -> 7
    growEdgeN != 0 || growTriN != 0 || rampN != 0 -> 8
    else -> DEVICE_TAKES
}

/** Спит ли организм, у которого есть подвижная частица. Проход по организмам и частицам спящих — раз в тик. */
private fun BodyState.movableAsleep(): Boolean {
    val s = sleep
    for (o in 0 until organismCount) {
        if (!s.asleep[o]) continue
        for (i in s.first[o]..s.last[o]) if (organismOf[i] == o && !isFixed(i)) return true
    }
    return false
}

/**
 * Массивы мира, в которые устройство пишет принятый тик (не копии): ровно то, что тик меняет и что нужно дальше (см.
 * начало файла). Массивы, которые Kotlin заводит в самом тике (applyPlasticity, updateMuscleScale), заводятся здесь так же.
 * [pressure] и [pressureN] — null, если давление касаний не копится. Состояние среды — через [acceptDeviceDrag].
 */
class DeviceTickSink internal constructor(
    val n: Int, val organisms: Int,
    val px: FloatArray, val py: FloatArray, val prevX: FloatArray, val prevY: FloatArray, val vx: FloatArray, val vy: FloatArray,
    val inContact: BooleanArray,
    val conRest: FloatArray, val conCount: Int, val triRestArea2: FloatArray, val triCount: Int,
    val conHold: ByteArray, val triHold: ByteArray,
    val conCellScale: FloatArray, val triCellScale: FloatArray, val muscleScaleOf: FloatArray,
    val pressure: FloatArray?, val pressureN: IntArray?,
)

fun BodyState.deviceTickSink(): DeviceTickSink {
    if (conHold.size < conA.size) conHold = conHold.copyOf(conA.size)
    if (triHold.size < triA.size) triHold = triHold.copyOf(triA.size)
    if (muscleScaleOf.size != muscleActivation.size) muscleScaleOf = FloatArray(muscleActivation.size)
    val pressureOn = contactPressure.size == n
    return DeviceTickSink(
        n, organismCount, px, py, prevX, prevY, vx, vy, inContact,
        conRest, conCount, triRestArea2, triCount, conHold, triHold,
        conCellScale, triCellScale, muscleScaleOf,
        if (pressureOn) contactPressure else null, if (pressureOn && contactPressureN.size == n) contactPressureN else null,
    )
}

/**
 * Состояние среды с устройства (положения начала тика, место начала покоя, удаление от него, запас среды и суммы
 * импульса организмов) — только бодрствующим: Kotlin обходит одних их (beginTickMotion, removeTickJitter, среда), а
 * устройство считает всех, и у спящих неподвижных его числа — мёртвое состояние, которое Kotlin не пишет. Массивы
 * заводятся, как их завёл бы тик Kotlin.
 */
fun BodyState.acceptDeviceDrag(jx: FloatArray, jy: FloatArray, ax: FloatArray, ay: FloatArray, drift: FloatArray,
                               fx: FloatArray, fy: FloatArray, cx: FloatArray, cy: FloatArray) {
    if (tickJitterX.size != n) { tickJitterX = FloatArray(n); tickJitterY = FloatArray(n) }
    if (orgSleepDrift2.size < n) { orgSleepDrift2 = FloatArray(n); sleepAnchorX = FloatArray(n); sleepAnchorY = FloatArray(n) }
    val s = sleep
    val any = s.asleepCount > 0
    for (i in 0 until n) {
        val o = organismOf[i]
        if (any && o >= 0 && s.asleep[o]) continue
        tickJitterX[i] = jx[i]; tickJitterY[i] = jy[i]; sleepAnchorX[i] = ax[i]; sleepAnchorY[i] = ay[i]
    }
    for (o in 0 until organismCount) {
        if (any && s.asleep[o]) continue
        orgSleepDrift2[o] = drift[o]; flowVX[o] = fx[o]; flowVY[o] = fy[o]; comAccX[o] = cx[o]; comAccY[o] = cy[o]
    }
}

/**
 * Конец принятого тика устройства: всё, что solveTick делает вокруг подшагов и пластичности, в его порядке. Устройство
 * уже посчитало начало тика (положения для среды, учёт импульса с липучками), подшаги и пластичность; итог лежит в
 * массивах мира ([deviceTickSink]). [backwards] — направление обхода связей после последнего подшага устройства.
 * Повтор solveTick (BodySimulation.kt): менять вместе с ним.
 */
fun BodyState.finishDeviceTick(backwards: Boolean) {
    // --- начало solveTick ---
    islandPhysTick++
    // splitDirtyBones и пересборка после разрывов — отказ до тика (deviceTickRefusal). Давление тика пришло с устройства;
    // раздавленных клеток в принятом тике нет (раздавливание — разрыв связи, событие).
    java.util.Arrays.fill(crushedCell, false)
    contacts?.workers = activeWorkers
    // Спящих нет (отказ): пробуждение по входам только отмечает организмы занятыми — это читает засыпание в конце тика.
    wakeByInput()
    islandsLastTick = 0
    islandCellsLastTick = 0
    // --- подшаги (устройство) ---
    sweepBackwards = backwards
    // Списки плавности мышц и дорастания пустеют на последнем подшаге (applyCellScaleLerp, applyGrowthLerp).
    lerpEdgeN = 0; lerpTriN = 0; growLerpN = 0; growLerpTriN = 0
    if (contacts != null && contactsOn) {
        // Стадия касаний каждого подшага сверяет контур и снимает «касания устарели» (prepareContactStage, finishContactStage).
        contactsVersion = structureVersion
        contactsStale = false
        // Привязки широкой фазы Kotlin остались от его последнего тика: при ближайшем подшаге Kotlin — полная перестройка.
        contacts!!.invalidateBroadphase()
    }
    // --- конец solveTick ---
    refreshSurface()
    burstByPressure(); removePersistentInversions()
    if (tearsPending && compactionDue()) rebuildTimed()
    updateSleep()
}

/** Счётчик засыпаний и пробуждений: сменился — устройство заливает мир заново (как и по structureStamp, deviceVersion). */
fun BodyState.sleepStamp(): Int = sleep.version
