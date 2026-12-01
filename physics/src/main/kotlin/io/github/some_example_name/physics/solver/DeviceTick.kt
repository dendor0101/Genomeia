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

    /**
     * Что это за устройство — для отчёта о баге (`.bug`): карта, драйвер, закон событий посреди тика. С вариантом Б биты мира
     * на карте и на процессоре расходятся на первом тике с событием (CUDA_PORT.md), и повтор должен знать, на чём шёл мир.
     */
    val description: String get() = ""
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
    // Раздавленные клетки тика — с нуля, как в начале solveTick: вариант Б отмечает их событиями подшагов этого тика
    // (applyDeviceTears), а лопание от давления в конце тика (finishDeviceTick) их читает.
    java.util.Arrays.fill(crushedCell, false)
    if (tearsPending) refreshSurface()
    wakeByInput()
}

/** Виды событий пределов длины на карте (вариант Б) — как EV_* в block.cuh. */
const val DEVICE_EV_PULL = 1
const val DEVICE_EV_MARK = 2
const val DEVICE_EV_CRUSH = 3
const val DEVICE_EV_GAP = 4
const val DEVICE_EV_MEMBRANE = 5
/**
 * Вариант Б, перед учётом событий подшага с карты: широкую фазу этого тика ведёт карта, и пары она в нём уже обновляла
 * (подшаг 0) — признаки здесь как после её обновления, тогда сброс от смены контура при учёте (updateSurface) тот же, что у
 * Kotlin посреди тика. Только у устройства: эталон варианта Б (DeferredTears) ведёт свою широкую фазу сам.
 */
fun BodyState.deviceBroadphaseThisTick() {
    contacts?.let { if (contactsOn) it.broadphaseOnDevice(invMass) }
}

/**
 * Вариант Б, перед учётом остановки на подшаге [step]: множители клеток связей и треугольников, которые ведёт плавность мышц
 * этого тика, — у Kotlin на этот подшаг, как у карты (lerpEdgeRange и lerpTriRange — те же числа, что её substep_lerps). У мира
 * с картой плавность идёт только на карте, а у Kotlin множители до конца тика — «было» (endCellScaleLerp). Заливка посреди
 * тика берёт множители задетых тел от Kotlin (кольца мышц у концов погибшего ребра): у остановки на подшаге раньше последнего
 * плавность следующего подшага их переписывает, а после последнего карта осталась бы с «было» (30.11, сцена «столкновение
 * мышечных тел»: связь 1.0 вместо 0.8 у эталона). Списки остаются: конец тика берёт множители с карты (readConCellScale) и
 * опустошает списки (finishDeviceTick).
 */
fun BodyState.deviceCellScaleLerpAt(step: Int) {
    if (lerpEdgeN == 0 && lerpTriN == 0) return
    val last = step == SUBSTEPS - 1
    val f = (step + 1).toFloat() / SUBSTEPS
    lerpEdgeRange(0, lerpEdgeN, f, last)
    lerpTriRange(0, lerpTriN, f, last)
}

/** События касаний на карте (вариант Б, кусок 2) — как EV_KILL и EV_PIERCE в block.cuh: гибель клетки (код несёт клетку) и пробой. */
const val DEVICE_EV_KILL = 6
const val DEVICE_EV_PIERCE = 7

/**
 * ГИБЕЛЬ КЛЕТОК КАСАНИЕМ С КАРТЫ — ВАРИАНТ Б (кусок 2): карта отметила клетки [cells] (по возрастанию номера) в решении
 * касаний подшага и досчитала подшаг с ними живыми; здесь, в конце подшага, — то, что applyKills делает сразу после решения
 * касаний: отломки на внешнюю сторону (по нынешним положениям — их устройство перенесло с карты), гибель, связи, заморозка,
 * выход из касаний, контур. Отличие от закона Kotlin — время (клетка замирает на 1/20 тика позже, отскок и скорости подшага шли
 * с ней живой, сдвиг отломков в скорость подшага не входит) и порядок: по номеру клетки, а не по порядку касаний.
 */
fun BodyState.applyDeviceKills(cells: IntArray, count: Int) {
    if (count == 0) return
    fractureOrientation.solve(cells, count, px, py, invMass)
    var any = false
    val ct = contacts
    for (k in 0 until count) {
        val v = cells[k]
        if (cellDead[v] || isFixed(v)) continue
        cellDead[v] = true
        deadCount++
        any = true
        killIncidentEdges(v)
        vx[v] = 0.0f; vy[v] = 0.0f; invMass[v] = 0.0f
        ct?.dropFromContacts(v)
    }
    if (any) refreshSurface()
}

/**
 * ПРОБУЖДЕНИЕ УДАРОМ С КАРТЫ — ВАРИАНТ Б, кусок 3 (точно, как Kotlin): касания подшага, будящие спящих ([sleepers] — в
 * порядке касаний, с повторами, как их обходит noteSleepContacts), — запросы пробуждения и их исполнение (applyWakeRequests:
 * масса, дрожь тика с места пробуждения, учёт импульса admitFrozen, наборы, пределы контура, широкая фаза). Карта стоит сразу
 * после сборки касаний подшага, а после этого готовит касания заново — как второй prepare у Kotlin. Положения спящих на
 * карте те же, что у Kotlin на начало тика (они не двигались). Разбуженные частицы — в [woken]: их учёт импульса и дрожь
 * тика карта берёт от Kotlin.
 */
fun BodyState.applyDeviceWakes(sleepers: IntArray, count: Int, woken: IndexRuns) {
    val s = sleep
    if (count == 0) return
    // Дрожь тика у мира с картой заводит приём её тика (acceptDeviceDrag), а Kotlin — начало своего тика (beginTickMotion):
    // удар на первом тике карты застал бы её незаведённой, и место пробуждения не записалось бы (wakeOrganism). Числа других
    // частиц здесь не важны: карта берёт от Kotlin только разбуженных.
    if (tickJitterX.size != n) { tickJitterX = FloatArray(n); tickJitterY = FloatArray(n) }
    // Организмы, которые проснутся: спят сейчас — в порядке первого запроса.
    val orgs = java.util.LinkedHashSet<Int>()
    for (k in 0 until count) {
        val o = organismOf[sleepers[k]]
        if (o >= 0 && s.asleep[o]) orgs.add(o)
        s.requestWake(sleepers[k])
    }
    applyWakeRequests()
    for (o in orgs) for (i in s.first[o]..s.last[o]) if (i in 0 until n && organismOf[i] == o) woken.add(i, i + 1)
}

/**
 * ПРОБОЙ С КАРТЫ — ВАРИАНТ Б (кусок 2): пробитые за подшаг рёбра [pa], [pb] (их список на карте — в порядке пар, как у
 * Kotlin) — в конце подшага, как applyPierce сразу после решения касаний: отломки по нынешним положениям, разрыв, контур.
 */
fun BodyState.applyDevicePierce(pa: IntArray, pb: IntArray, count: Int) {
    if (count == 0) return
    fractureOrientation.solvePierced(pa, pb, count, conOfEdge, conDead, conCount, px, py, invMass)
    for (k in 0 until count) {
        val e = baked.edgeOf(pa[k], pb[k])
        if (e < 0 || baked.edgeDead[e]) continue
        val c = conOfEdge[e]
        if (c < 0 || c >= conCount || conDead[c]) continue
        if (isTempEdge(e)) { retireTempEdge(e); continue }
        markLinkTorn(c); conDead[c] = true; tearsPending = true
        killEdgeNow(e)
        piercedCount++
    }
    refreshSurface()
}

/**
 * СОБЫТИЯ ПРЕДЕЛОВ ДЛИНЫ С КАРТЫ — ВАРИАНТ Б (решение автора 29.11: «Вариант Б лучше подходит»; CUDA_PORT.md). Карта в миг
 * события уже погасила связи ребра и его треугольники и пошла дальше; здесь, в конце подшага события, — остальное, что делает
 * solveLinkLimitViolation: отметка разрыва (markLinkTorn), гибель ребра у Kotlin (killEdgeNow: деление организма, пределы
 * соседних связей, кольца мышц, очередь и журнал разрывов), раздавленные клетки и счётчики; затем контур (refreshSurface —
 * он же пишет задетые тела в журнал устройства). С подшага s+1 карта идёт с этим. Отличие от закона Kotlin — только время:
 * у Kotlin всё это сразу, посреди подшага (трещина за подшаг растёт не дальше одного кольца, свежий край раны сталкивается со
 * следующего подшага). [events] — (связь shl 3) or вид (DEVICE_EV_*), по возрастанию связи: у карты порядок от атомиков, а
 * здесь он от номеров — один на любой карте. Положения Kotlin в этот миг — на начало тика, и ничто здесь их не читает.
 */
fun BodyState.applyDeviceTears(events: IntArray, count: Int) {
    for (k in 0 until count) {
        val c = events[k] ushr 3
        val kind = events[k] and 7
        // Ребро уже погибло (страховка: связи ребра в одном наборе, и карта гасит их все разом) — у Kotlin его связь не рвётся
        // второй раз. По ребру, а не по связи: связь в миг события уже мертва (эталон, DeferredTears.kt).
        if (kind != DEVICE_EV_MARK && baked.edgeDead[conEdge[c]]) continue
        val i = conA[c]; val j = conB[c]
        val mus = conMuscle[c]
        markLinkTorn(c)
        when (kind) {
            DEVICE_EV_MARK -> { dbgTornPull++; if (mus >= 0) dbgTornPullMuscle++ }
            DEVICE_EV_CRUSH -> {
                conDead[c] = true; tearsPending = true; killEdgeNow(conEdge[c])
                crushedCell[i] = true; crushedCell[j] = true
                dbgTornCrush++; if (mus >= 0) dbgTornCrushMuscle++
            }
            DEVICE_EV_GAP -> { conDead[c] = true; tearsPending = true; killEdgeNow(conEdge[c]); membranePassCount++; SealStats.torn++ }
            DEVICE_EV_MEMBRANE -> { conDead[c] = true; tearsPending = true; killEdgeNow(conEdge[c]); membraneTearCount++ }
            else -> { conDead[c] = true; tearsPending = true; killEdgeNow(conEdge[c]); dbgTornPull++; if (mus >= 0) dbgTornPullMuscle++ }
        }
    }
    refreshSurface()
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
 * [broadphaseStale] — вариант Б: событие подшага после последнего обновления пар тика (подшаг 18 или 19) сменило контур
 * (applyDeviceTears), и широкая фаза карты его ещё не видела: её признаки остаются сброшенными, первое обновление следующего
 * тика — полное, как у Kotlin после такого разрыва. Повтор solveTick (BodySimulation.kt): менять вместе с ним.
 */
fun BodyState.finishDeviceTick(backwards: Boolean, broadphaseStale: Boolean = false) {
    // --- начало solveTick ---
    islandPhysTick++
    // splitDirtyBones, пересборка после разрывов и раздавленные клетки с нуля — в deviceTickBegin, до тика устройства. Давление
    // тика пришло с устройства; раздавленные клетки тика — от событий варианта Б (applyDeviceTears).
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
        contacts!!.clearStale()
        // Широкую фазу этого тика вела карта: она годна там, а данные Kotlin — до переноса (importDeviceBroadphase, кусок
        // 29). Прежде здесь был полный сброс — и биты на тиках после событий расходились с Kotlin без карты (CUDA_PORT.md).
        // Отметки неподвижной сетки и массы для решений между тиками — как после тика здесь (кусок 30).
        val ct = contacts!!
        val bp = ct.bpValid; val stat = ct.staticValid
        // Пометки событий последнего подшага (markPending) карта не видела — остаются: следующая заливка велит ей перестроить
        // широкую фазу целиком (закон широкой фазы карты, BoundaryContacts.deviceLawWhole).
        ct.broadphaseOnDevice(invMass, keepPending = broadphaseStale)
        if (broadphaseStale) { ct.bpValid = bp; ct.staticValid = stat }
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

/**
 * Вариант Б, запасной путь: учёт событий карты в этом тике уже был ([applyDeviceTears]), а досчитать тик карта не может —
 * тик целиком считает Kotlin. Широкая фаза — заново здесь, обе сетки с нуля: снимок начала тика на карте могла сменить
 * заливка посреди тика.
 */
fun BodyState.dropDeviceBroadphaseAfterEvents() {
    val ct = contacts ?: return
    ct.bpValid = false; ct.staticValid = false
    ct.dropDeviceBroadphase()
}

/**
 * Эталон Kotlin в сверках карты — широкая фаза законом карты (BoundaryContacts.deviceLawWhole): есть пометки событий —
 * ближайшее обновление пар целиком, как у карты. Только сверки (CudaDeviceCheck); игра не зовёт.
 */
fun BodyState.deviceLawBroadphase() { contacts?.deviceLawWhole() }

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
    // Пометки событий (markPending) — тоже: карта их не разбирает, и обновление у неё целиком (exportContactPairs).
    return contactsOn && (!ct.bpValid || !ct.staticValid || ct.hasPending)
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
    // Новое тело после тика карты (30.11, шаг 1 нового закона Kotlin: дописывание признаков не сбрасывает, вершины тела —
    // пометками): у карты — прежние x.n частиц, вершины тела разложит по пометкам ближайшее обновление здесь. Посреди тика
    // ([valid]) мир не растёт; меньше частиц — уплотнение: признаки тогда сброшены, и обновление полное.
    val grown = x.n < n && !valid && ct.bpValid && ct.staticValid
    if (x.n != n && !grown) {
        check(!ct.bpValid && !ct.staticValid) { "широкая фаза с карты на ${x.n} частиц, а в мире $n, и она годна" }
        ct.dropDeviceBroadphase(); return
    }
    ct.importBroadphase(x.n, x.bpX, x.bpY, x.bpSweep, x.movers, x.gridKey, x.gridV, x.staticKey, x.staticV, x.pairA, x.pairB, valid)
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
