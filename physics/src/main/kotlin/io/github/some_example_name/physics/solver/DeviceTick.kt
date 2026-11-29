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
 * Широкую фазу касаний ведёт устройство и держит у себя между тиками (куски 29–30): от истории привязок зависит набор пар,
 * а с ним и биты (пробой ищется и через дальних партнёров), поэтому полная перестройка после тика устройства расходилась
 * с Kotlin. Kotlin забирает её, только когда тик считает сам или устройство уходит ([importDeviceBroadphase]).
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

/**
 * ЖУРНАЛ УСТРОЙСТВА (задание автора 29.11: события на карте — инкрементально и локально). Что мир поменял между тиками
 * устройства: частицы, чьи тела устройство заливает заново ([cell], [range]), или «всё» ([everything]: постоянные мира,
 * новое тело, уплотнение, тик за Kotlin). Пишут его изменяющие вызовы PhysicsWorld (changed) и конец тика у процессора
 * (finishDeviceTick); читает и чистит устройство перед заливкой. Мира без устройства журнал не касается: его нет.
 */
class DeviceJournal {
    /** Всё заново: следующая заливка — целиком. Новый журнал начинает с неё. */
    var all = true; private set
    /** Задетые отрезки частиц [from, to) подряд по парам; тело каждой частицы устройство заливает заново целиком. */
    var ranges = IntArray(64); private set
    var rangeCount = 0; private set

    /** Задета частица [i]; меньше нуля — всё. */
    fun cell(i: Int) = range(i, i + 1)

    /** Задеты частицы [list] (первые [count]). */
    fun cells(list: IntArray, count: Int) { for (k in 0 until count) cell(list[k]) }

    /** Задеты частицы [from, to); [from] меньше нуля — всё. */
    fun range(from: Int, to: Int) {
        if (from < 0) { all = true; return }
        if (all) return
        if (2 * rangeCount + 2 > ranges.size) ranges = ranges.copyOf(2 * ranges.size)
        ranges[2 * rangeCount] = from; ranges[2 * rangeCount + 1] = to; rangeCount++
    }

    fun everything() { all = true }

    /** Устройство взяло журнал в заливку: дальше копится заново. */
    fun clear() { all = false; rangeCount = 0 }
}

/** Устройство берёт тик. Иначе — причина отказа (номер в [DEVICE_REFUSALS]). */
const val DEVICE_TAKES = 0

/** Причины отказа устройства от тика по номерам [deviceTickRefusal] (для счётчиков и печати). */
val DEVICE_REFUSALS = arrayOf("берёт", "пустой мир", "тяга мышью", "пересборка после разрывов", "раскол костей",
    "отладка решателя", "режим обхода")

/**
 * Начало тика устройства — до отказа и до тика на устройстве, в порядке начала solveTick: пересмотр помеченных костей
 * (splitDirtyBones), контур после разрывов (refreshSurface при tearsPending — разрыв связи игрой между тиками, killEdge,
 * оставляет его непересобранным до тика) и пробуждение по входам (мышцы, липучки, мышь, толчки игры — wakeByInput). Всё
 * это может задеть тела и разбудить организм, и устройство должно взять мир уже таким. До 29.11 кости и контур были
 * отказом (тик целиком у Kotlin и заливка мира целиком после него). Если тик потом считает Kotlin, solveTick зовёт их ещё
 * раз — без последствий: пометок и непересобранных вершин уже нет, занятые отмечены, разбуженные не спят. Между ними в
 * solveTick только islandPhysTick и обнуление давления касаний — ни кости, ни контур их не читают.
 */
fun BodyState.deviceTickBegin() {
    splitDirtyBones()
    if (tearsPending) refreshSurface()
    wakeByInput()
}

/**
 * Почему устройство не может взять тик этого мира (после входов тика и [deviceTickBegin]), или [DEVICE_TAKES]. Мышь —
 * работа процессора в начале solveTick, редкая. Раскол костей и пересборку после разрывов делает [deviceTickBegin]: их
 * отказы остались сторожами (не должны случаться).
 */
fun BodyState.deviceTickRefusal(): Int = when {
    n == 0 -> 1
    dragId >= 0 -> 2
    // Порванные связи ждут уплотнения (tearsPending) многие тики — это устройству не мешает: мёртвые связи у него в
    // выгрузке, а уплотнение — в конце тика у процессора. Мешал бы только непересобранный контур (refreshSurface) — его
    // пересобирает deviceTickBegin; без tearsPending непересобранных вершин между тиками не бывает (гибель и рождение
    // клетки, кость, свободная частица, выключение касаний клетки пересобирают сразу).
    baked.dirtyCount != 0 -> 3
    boneDirtyN != 0 -> 4
    watchCell >= 0 || dbgContactHook != null || dbgSubstepHook != null -> 5
    // Устройство меняет направление обхода раз в подшаг: при одном проходе за подшаг это оба режима SWEEP_FLIP.
    (sweepFlip != 1 && sweepFlip != 2) || SOLVER_ITERS != 1 || CANCEL_INTERNAL_DRIFT || CONTACT_BEFORE_INTEGRATE -> 6
    else -> DEVICE_TAKES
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
 * импульса организмов) — только бодрствующим: Kotlin обходит одних их (beginTickMotion, removeTickJitter, среда), а у
 * спящих числа устройства — мёртвое состояние, которое Kotlin не пишет (пробуждение ставит его заново). Массивы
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
        // Удаление от места покоя Kotlin каждый тик обнуляет у всех организмов (removeTickJitter), у спящих оно так и 0 —
        // и у карты тоже: его — всем.
        orgSleepDrift2[o] = drift[o]
        if (any && s.asleep[o]) continue
        flowVX[o] = fx[o]; flowVY[o] = fy[o]; comAccX[o] = cx[o]; comAccY[o] = cy[o]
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
    // splitDirtyBones и пересборка после разрывов — в deviceTickBegin, до тика устройства. Давление тика пришло с устройства;
    // раздавленных клеток в принятом тике нет (раздавливание — разрыв связи, событие).
    java.util.Arrays.fill(crushedCell, false)
    contacts?.workers = activeWorkers
    // Пробуждение по входам — уже в deviceTickBegin, до тика устройства.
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
        // Широкую фазу этого тика вела карта: она годна там, а данные Kotlin — до переноса (importDeviceBroadphase, кусок
        // 29). Прежде здесь был полный сброс — и биты на тиках после событий расходились с Kotlin без карты (CUDA_PORT.md).
        // Отметки неподвижной сетки и массы для решений между тиками — как после тика здесь (кусок 30).
        contacts!!.broadphaseOnDevice(invMass)
    }
    // --- конец solveTick ---
    refreshSurface()
    burstByPressure(); removePersistentInversions()
    if (tearsPending && compactionDue()) rebuildTimed()
    updateSleep()
}

/**
 * СОБЫТИЕ ПОСРЕДИ ТИКА: тик дальше подшага события [fromStep] — у Kotlin, от состояния устройства посреди тика. Устройство
 * посчитало начало тика и подшаги 0 until fromStep без событий и записало итог в массивы мира ([deviceTickSink] — на начало
 * подшага fromStep; давление касаний — накопленное за эти подшаги; [acceptDeviceDrag] — положения начала тика) и учёт
 * импульса ([acceptDeviceMomentum]). Здесь — то, что solveTick делает у процессора до подшагов (как в [finishDeviceTick]),
 * затем подшаги fromStep until SUBSTEPS с событием и весь конец тика. [backwards] — направление обхода связей после
 * подшага fromStep − 1. [fromStep] — чётный: список пар касаний обновляется на чётных подшагах, а на нечётном берётся с
 * прошлого (у устройства он свой), так что продолжение идёт с той же фазы обновления, что и тик целиком. Повтор solveTick:
 * менять вместе с ним.
 */
fun BodyState.resumeDeviceTick(fromStep: Int, backwards: Boolean) {
    require(fromStep % 2 == 0) { "продолжение тика — с чётного подшага" }
    islandPhysTick++
    java.util.Arrays.fill(crushedCell, false)
    contacts?.workers = activeWorkers
    islandsLastTick = 0
    islandCellsLastTick = 0
    sweepBackwards = backwards
    // Широкая фаза — с карты на подшаге fromStep (устройство перенесло её до вызова, importDeviceBroadphase с valid, кусок
    // 29): Kotlin продолжает обновлением по месту, как без карты.
    solveSubsteps(DT / SUBSTEPS, null, fromStep)
    refreshSurface()
    applyPlasticity(DT)
    burstByPressure(); removePersistentInversions()
    if (tearsPending && compactionDue()) rebuildTimed()
    updateSleep()
}

/**
 * Учёт импульса посреди тика с устройства: [root] — корень группы частицы (наименьшая частица группы), цели и признак
 * опоры частиц (TickMomentum.importMidTick). Без учёта импульса — ничего.
 */
fun BodyState.acceptDeviceMomentum(root: IntArray, tx: DoubleArray, ty: DoubleArray, tl: DoubleArray, blk: BooleanArray) {
    if (!cancelSpinOn) return
    tickMomentum.importMidTick(root, tx, ty, tl, blk, organismOf, sleep, cellDead)
}

/** Счётчик засыпаний и пробуждений: сменился — устройство заливает мир заново (как и по structureStamp, deviceVersion). */
fun BodyState.sleepStamp(): Int = sleep.version

/**
 * Широкая фаза на устройстве (кусок 29): то, что Kotlin держит после обновления пар, — привязки [n] частиц, подвижные
 * вершины, записи подвижной и неподвижной сеток (ключ ячейки, вершина), список пар в каноническом порядке.
 */
class DeviceBroadphaseState(
    val n: Int, val bpX: FloatArray, val bpY: FloatArray, val bpSweep: FloatArray, val movers: IntArray,
    val gridKey: LongArray, val gridV: IntArray, val staticKey: LongArray, val staticV: IntArray,
    val pairA: IntArray, val pairB: IntArray,
)

/**
 * Данные широкой фазы мира — на устройстве (после его тика, finishDeviceTick): прежде чем считать самому (отказ,
 * отброшенный тик, продолжение посреди тика) или выгружать мир, Kotlin забирает их ([importDeviceBroadphase]).
 */
fun BodyState.broadphaseOnDevice(): Boolean = contacts?.heldByDevice == true

/**
 * Заливка мира на устройство оставляет ему его широкую фазу (кусок 30): её данные у него, а ближайшее обновление пар что-то
 * из них читает — неподвижную сетку (она годна) и, если годна и подвижная часть, всё остальное. Тогда выгрузка их не
 * несёт (exportContactPairs с keep), а Kotlin их не забирает: прежде (кусок 29) они ехали с устройства в Kotlin и обратно
 * на каждой заливке. Неподвижная сетка недействительна — обновление полное и собирает обе сетки с нуля: данные не нужны.
 */
fun BodyState.deviceKeepsBroadphase(): Boolean {
    val ct = contacts ?: return false
    return contactsOn && ct.heldByDevice && ct.staticValid
}

/**
 * Признаки широкой фазы сброшены: ближайшее обновление пар перестраивает её. Сбрасывают их события между тиками, а те
 * меняют и счётчики, по которым устройство заливает мир заново; сброс без них устройство тоже берёт заливкой (кусок 30).
 */
fun BodyState.broadphaseReset(): Boolean {
    val ct = contacts ?: return false
    return contactsOn && (!ct.bpValid || !ct.staticValid)
}

/**
 * Перенести широкую фазу с устройства [s] (кусок 29). [valid] — устройство уже обновляло пары в этом тике (продолжение
 * посреди тика): признаки годности ставятся; иначе — как есть, их сбрасывают события Kotlin между тиками. Если
 * неподвижная сетка недействительна, обновление полное и собирает обе сетки с нуля (как и при новом числе частиц: новое
 * тело, уплотнение — признаки тогда сброшены), — данные не нужны и не переносятся.
 */
fun BodyState.importDeviceBroadphase(s: () -> DeviceBroadphaseState, valid: Boolean) {
    val ct = contacts ?: return
    if (!ct.heldByDevice) return
    if (!valid && !ct.staticValid) { ct.dropDeviceBroadphase(); return }
    val x = s()
    if (x.n != n) {
        check(!ct.bpValid && !ct.staticValid) { "широкая фаза с карты на ${x.n} частиц, а в мире $n, и она годна" }
        ct.dropDeviceBroadphase(); return
    }
    ct.importBroadphase(n, x.bpX, x.bpY, x.bpSweep, x.movers, x.gridKey, x.gridV, x.staticKey, x.staticV, x.pairA, x.pairB, valid)
}

/**
 * Событие посреди тика (кусок 29): устройство посчитало подшаги до него, обновляя пары, — его широкая фаза на этом
 * подшаге годна; Kotlin берёт её и продолжает тик ([resumeDeviceTick]) обновлением по месту, как без устройства.
 */
fun BodyState.importDeviceBroadphaseMidTick(s: () -> DeviceBroadphaseState) {
    val ct = contacts ?: return
    if (!contactsOn) return
    ct.broadphaseOnDevice(null)
    importDeviceBroadphase(s, valid = true)
}

/**
 * Отпечаток постоянных мира, которые устройство берёт только при заливке: признаки (множители клеток, мягкость, волокна,
 * площади, изгиб, мягкий старт касаний, кости, разрывы, рамка, учёт импульса, касания, гибель от проникновения) и числа
 * (среда, рамка, пороги разрыва, масштаб). Их меняют и вызовы PhysicsWorld, и стенды прямо в полях — например, первая
 * команда мышцы включает множители клеток у всего мира (setCellScale). Сменился — заливка заново. Десятки полей за тик.
 */
fun BodyState.deviceConstantsStamp(): Long {
    var x = -0x340d631b7bdddcdbL
    fun mix(v: Long) { x = (x xor v) * 0x100000001b3L }
    fun b(v: Boolean) = mix(if (v) 1L else 0L)
    fun f(v: Float) = mix(v.toRawBits().toLong())
    b(cellScalesOn); b(softnessOn); b(fibersOn); b(areasOn); f(bendCompliance()); mix(bendLevel.toLong()); b(rampN > 0)
    b(bonesRigid); b(tearingOn); b(membranePassTear); b(cancelSpinOn); b(contactsOn); b(deepKillOn); b(crushBurstOn)
    b(boundsOn); f(boundsMinX); f(boundsMinY); f(boundsMaxX); f(boundsMaxY)
    val env = environment
    f(env.gravityY); f(env.mediumDrag); f(env.normalDrag); f(env.normalDragQuadratic); f(env.softCompliance)
    f(env.areaCompliance); f(env.contactFriction)
    f(fiberThicken); f(linkTearStrain); f(tendonTear); f(membraneTearStrain); f(pressureBurst); f(tangentDrag)
    f(muscleContraction); f(muscleRateContract); f(muscleRateRelax); f(linkScale)
    mix(sweepFlip.toLong()); mix(trapKillTicks.toLong()); b(trapKillFolds)
    return x
}
