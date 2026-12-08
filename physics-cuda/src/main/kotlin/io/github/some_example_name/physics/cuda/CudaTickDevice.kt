package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.JointsExport
import io.github.some_example_name.physics.TickInputExport
import io.github.some_example_name.physics.acceptDeviceMomentum
import io.github.some_example_name.physics.applyDeviceKills
import io.github.some_example_name.physics.applyDevicePierce
import io.github.some_example_name.physics.applyDeviceTears
import io.github.some_example_name.physics.applyDeviceWakes
import io.github.some_example_name.physics.DEVICE_EV_KILL
import io.github.some_example_name.physics.DEVICE_EV_PIERCE
import io.github.some_example_name.physics.deviceBroadphaseThisTick
import io.github.some_example_name.physics.deviceCellScaleLerpAt
import io.github.some_example_name.physics.dropDeviceBroadphaseAfterEvents
import io.github.some_example_name.physics.resumeDeviceTick
import io.github.some_example_name.physics.DEVICE_REFUSALS
import io.github.some_example_name.physics.DEVICE_TAKES
import io.github.some_example_name.physics.DeviceJournal
import io.github.some_example_name.physics.RefreshRanges
import io.github.some_example_name.physics.linkRangeOf
import io.github.some_example_name.physics.organismSpan
import io.github.some_example_name.physics.sleepFlagsInto
import io.github.some_example_name.physics.triIdRangeOf
import io.github.some_example_name.physics.triRangeOf
import io.github.some_example_name.physics.DT
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.TickDevice
import io.github.some_example_name.physics.acceptDeviceDrag
import io.github.some_example_name.physics.deviceConstantsStamp
import io.github.some_example_name.physics.deviceTickBegin
import io.github.some_example_name.physics.deviceTickRefusal
import io.github.some_example_name.physics.exportImmune
import io.github.some_example_name.physics.deviceTickSink
import io.github.some_example_name.physics.exportJoints
import io.github.some_example_name.physics.exportTickInput
import io.github.some_example_name.physics.finishDeviceTick
import io.github.some_example_name.physics.importDeviceBroadphase
import io.github.some_example_name.physics.importDeviceBroadphaseMidTick
import io.github.some_example_name.physics.broadphaseOnDevice
import io.github.some_example_name.physics.broadphaseReset
import io.github.some_example_name.physics.deviceKeepsBroadphase
import io.github.some_example_name.physics.sleepStamp
import io.github.some_example_name.physics.structureStamp
import io.github.some_example_name.physics.velocityFastNow

/**
 * УСТРОЙСТВО ТИКА НА КАРТЕ CUDA (этапы 3 и 5, docs/CUDA_PORT.md): PhysicsWorld.tickDevice — тик решателя целиком цепочкой
 * [CudaTick], биты — как solveTick Kotlin (что делает процессор до и после — physics/solver/DeviceTick.kt).
 *
 * Мир живёт на карте между тиками и заливается заново, когда процессор поменял его так, что карта этого не видит:
 * топология (structureStamp), сон (sleepStamp), материал клеток и прочее (BodyState.deviceVersion), число частиц, а также
 * после любого тика за Kotlin (отказ или отброшенный тик). Иначе перед тиком на карту идут только положения и скорости —
 * их между тиками меняет процессор (скорость жгутика, перестановка, рамка мира после шага).
 *
 * СОБЫТИЯ (этап 3). Тик с событием физики (разрыв, раздавливание, гибель, пробой, удар по спящему) — посреди тика: карта
 * считает подшаги до чётного подшага не позже события, Kotlin продолжает с него (midTick, resumeDeviceTick). Тик с
 * событием на подшагах 0–1, с нехваткой места широкой фазы или прочими флагами, с порванной липучкой и с костью у рамки
 * мира отбрасывается целиком: мир Kotlin к этому времени не тронут, и тик считает Kotlin от того же начала тика. Следующий
 * тик карты — с заливки.
 *
 * Цена: заливка — выгрузка мира у Kotlin (exportSubstep и касания) и копия на карту; принятый тик — чтение положений,
 * скоростей, длин покоя и состояния среды обратно (~60 байт на частицу и 12 на связь по PCIe).
 *
 * Поток: контекст CUDA делается текущим для потока, который зовёт тик (поток симуляции игры может смениться).
 */
class CudaTickDevice(
    private val useGraph: Boolean = true,
    /**
     * События пределов длины посреди тика по варианту Б (решение автора 29.11): карта гасит связь сама, учёт — у Kotlin в
     * конце подшага, тик дальше на карте. false (-Dcuda.eventsB=0) — по-старому: тик с событием — Kotlin с подшага события
     * (до шага 1 нового закона Kotlin — биты как у Kotlin; с 30.11 широкая фаза — законом карты: после событий пары
     * целиком, у Kotlin по месту; сверки «карта = Kotlin» сверяют закон карты, CudaDeviceCheck.deviceLaw).
     */
    private val eventsOn: Boolean = System.getProperty("cuda.eventsB", "1") == "1",
) : TickDevice {
    private var cu: CudaDriver? = null
    private var dev = 0
    private var gpu: CudaSubstep? = null
    private var chain: CudaTick? = null
    private var thread: Thread? = null
    private var stale = true
    private var lastWorld: PhysicsWorld? = null
    private var constantsStamp = 0L
    private var immune = ByteArray(0)
    private var structure = 0
    private var sleepVer = 0
    private var version = 0
    private var count = 0

    /**
     * Досчёт тика после остановки ставит все подшаги до конца, не глядя на неё (только сверки, CudaTick.resumeAll): подшаги
     * за остановкой карта проходит холостыми, и итог обязан быть тем же, что у досчёта, который смотрит остановку.
     */
    var resumeAll = false
        set(v) { field = v; chain?.resumeAll = v }

    /** Тиков, посчитанных картой. */
    var deviceTicks = 0L; private set
    /** Заливок мира на карту. */
    var uploads = 0L; private set
    /** Тиков карты, отброшенных из-за события (их посчитал Kotlin). */
    var dropped = 0L; private set
    /** Отказов до тика по причинам (номера DEVICE_REFUSALS). */
    val refusals = LongArray(DEVICE_REFUSALS.size)
    /** Причина последнего отброшенного тика. */
    var lastDrop = ""; private set

    /** Название карты (после первого тика). */
    val deviceName: String get() = cu?.let { it.deviceName(dev) } ?: "—"

    /**
     * Для отчёта о баге: карта и драйвер (CUDA версии драйвера) и закон событий посреди тика. До первого тика карта ещё не
     * открыта — тогда её спрашивают отдельно (cardName).
     */
    override val description: String get() {
        val d = cu
        val card = if (d != null) "${d.deviceName(dev)}, драйвер CUDA ${cudaVersion(d.driverVersion)}" else cardName()
        return "CUDA: $card, события посреди тика — " + if (eventsOn) "вариант Б" else "по-старому (тик с событием — у Kotlin)"
    }

    /** Заливок по причинам (номера UPLOAD_*, имена — UPLOAD_NAMES) — для отчёта. */
    val uploadWhy = LongArray(UPLOAD_NAMES.size)
    /** Почему мир карты устарел ([stale]): первая заливка, отказ, отброшенный тик или событие посреди тика. */
    private var staleWhy = UPLOAD_FIRST

    override fun tick(world: PhysicsWorld): Boolean {
        // Другой мир (игра пересоздала мир физики: рестарт, загрузка) — его счётчики могут совпасть с прежними.
        if (world !== lastWorld) {
            releaseBroadphase()
            lastWorld?.state?.deviceJournal = null
            lastWorld = world; stale = true; staleWhy = UPLOAD_FIRST
            journal.everything(); world.state.deviceJournal = journal
        }
        val st = world.state
        st.deviceTickBegin()
        val r = st.deviceTickRefusal()
        if (r != DEVICE_TAKES) {
            // Тик считает Kotlin: широкая фаза — с карты, как после её прошлого тика (кусок 29).
            gpu?.let { g -> st.importDeviceBroadphase({ g.broadphase.state(fromSnapshot = false) }, valid = false) }
            refusals[r]++; stale = true; staleWhy = UPLOAD_REFUSED; return false
        }
        val g = open()
        val c = chain!!
        val tStart = System.nanoTime() // время — только для отчёта (timeReport), на логику не влияет
        // Постоянные мира карты (признаки и числа заливки): их меняют и без смены топологии — мягкий старт касаний при
        // дорастании, первая команда мышцы (множители клеток), среда мира.
        val constants = st.deviceConstantsStamp()
        var tUp = 0L
        // Причина заливки — только для отчёта (report): какие перемены чаще всего заставляют заливать мир заново.
        val upWhy = when {
            stale -> staleWhy
            st.n != count -> UPLOAD_COUNT
            st.structureStamp() != structure -> UPLOAD_STRUCTURE
            st.sleepStamp() != sleepVer -> UPLOAD_SLEEP
            st.deviceVersion != version -> UPLOAD_VERSION
            constants != constantsStamp -> UPLOAD_CONSTANTS
            // Признаки широкой фазы Kotlin сбрасывают только события, а они меняют и счётчики выше. Сброшены без них — карта
            // без заливки повела бы её дальше по месту, а Kotlin перестроил бы: заливка (кусок 30; не должна случаться).
            st.broadphaseReset() -> UPLOAD_BROADPHASE
            else -> -1
        }
        if (upWhy >= 0) {
            uploadWhy[upWhy]++
            val t = System.nanoTime()
            // Широкую фазу вела карта и её данные нужны ближайшему обновлению — они остаются на карте (кусок 30); прежде
            // (кусок 29) ехали в Kotlin и обратно. Иначе обновление полное (или данные у Kotlin): переносить нечего.
            // Новое тело (частиц больше, чем у прошлой заливки): по шагу 1 нового закона Kotlin признаки годны, а вершины тела —
            // пометками; данные карты — на прежнее число частиц, поэтому их забирает Kotlin (importDeviceBroadphase), а карта
            // перестраивает широкую фазу целиком (пометки, BoundaryContacts.deviceLawWhole).
            val keep = st.deviceKeepsBroadphase() && st.n == count
            // ЗАЛИВКА ПО КУСКАМ (29.11): мир на карте от прошлой заливки, Kotlin поменял его между тиками только в телах из
            // журнала (DeviceJournal) — заново идут они и наборы с новой версией. После тика Kotlin (отказ, отброшенный тик,
            // событие посреди тика) — так же, но массивы, которые карта ведёт сама, — целиком из Kotlin (resync). Иначе
            // (первая заливка, постоянные мира, новое тело, уплотнение) — заливка целиком.
            val afterKotlin = stale && (staleWhy == UPLOAD_REFUSED || staleWhy == UPLOAD_DROPPED || staleWhy == UPLOAD_MID)
            if ((!stale || afterKotlin) && layoutFlags(st) == layoutFlagsSeen && !journal.all && c.patchable(st) && buildRanges(world, st)) {
                // Широкая фаза: держит карта — остаётся; сброшена событием (смерть клетки, сон) — Kotlin её данных не берёт
                // (importDeviceBroadphase их бросает), карта перестроит её целиком сама.
                if (keep) bpKept++ else st.importDeviceBroadphase({ g.broadphase.state(fromSnapshot = false) }, valid = false)
                c.patch(st, ranges, resync = afterKotlin, keep = keep)
                // Положения и скорости (их между тиками меняет игра), покой, неуязвимость и мягкий старт — целиком, как у тика
                // без заливки: в журнал они не идут.
                g.writeMotion(st.px, st.py, st.prevX, st.prevY, st.vx, st.vy)
                g.writeCalmZero(st.sleep.calmTicks)
                if (immune.size != st.n) immune = ByteArray(st.n)
                st.exportImmune(immune)
                g.writeGrowth(immune, st.contactRamp)
            } else {
                if (keep) bpKept++ else st.importDeviceBroadphase({ g.broadphase.state(fromSnapshot = false) }, valid = false)
                c.start(st, keep)
            }
            uploads++
            journal.clear(); rememberSleep(st)
            structure = st.structureStamp(); sleepVer = st.sleepStamp(); version = st.deviceVersion; count = st.n
            constantsStamp = constants; layoutFlagsSeen = layoutFlags(st)
            stale = false
            tUp = System.nanoTime() - t; timeUpload += tUp; uploadsTimed++; timeUploadAll += tUp
        } else {
            g.writeMotion(st.px, st.py, st.prevX, st.prevY, st.vx, st.vy)
            g.writeCalmZero(st.sleep.calmTicks)
            // Метки неуязвимости делящихся и мягкий старт касаний пишет каждый тик дорастание (easeNewborn).
            if (immune.size != st.n) immune = ByteArray(st.n)
            st.exportImmune(immune)
            g.writeGrowth(immune, st.contactRamp)
        }
        val input = st.exportTickInput()
        val joints = st.exportJoints()
        val fast = st.velocityFastNow(0)
        val tGpu = System.nanoTime()
        val captures = c.captures; val firstTick = c.ticksSinceStart == 0
        if (useGraph) c.tickGraph(input, joints, fast) else { c.tick(input, joints, fast); g.driver.streamSync(0L) }
        // Вариант Б: карта стоит после подшага с событиями — их учёт у Kotlin, топология на карту, тик дальше.
        lastEventStep = -1; wokeThisTick = false; motionSaved = false; flowsSaved = false
        // Остановка карты после подшага (флаги или события) снимается сразу: заливки и разбор ниже запускают ядра.
        val halt = c.takeHalt()
        val b = if (g.eventsOn && halt != 0) eventsB(world, st, g, c, fast, halt) else null
        val bookkept = lastEventStep >= 0 || wokeThisTick
        // Итог тика — одним копированием в запас чтений (флаги ниже и приём итога берут байты оттуда).
        g.gatherTickResults()
        val tAfter = System.nanoTime()
        timeIn += tGpu - tStart - tUp; timeGpu += tAfter - tGpu; timedTicks++
        timeInAll += tGpu - tStart - tUp; timeGpuAll += tAfter - tGpu
        // Первый тик после заливки (с записью графа или сверенным графом) и прочие тики с записью графа.
        if (firstTick) {
            if (c.captures != captures) { timeFirst += tAfter - tGpu; firstTicks++ } else { timeFirstKept += tAfter - tGpu; firstKeptTicks++ }
        } else if (c.captures != captures) { timeCapture += tAfter - tGpu; captureTicks++ }
        val why = b ?: dropReason(g, c)
        if (why != null) {
            // Карта могла погасить связи событий варианта Б, которых Kotlin не примет: копии хоста этих массивов — долой.
            if (g.eventsOn) g.forgetEventKills()
            if (bookkept) {
                // Учёт событий этого тика у Kotlin уже был (вариант Б), а досчитать тик карта не может: тик целиком у Kotlin с
                // этим учётом — разрывы, которые карта сделала в этом тике, у него с начала тика (отличие от закона, редкое:
                // флаги, нехватка места, липучка или кость у рамки после события). Широкая фаза — у Kotlin заново: снимок
                // начала тика на карте мог уйти с заливкой посреди тика.
                st.dropDeviceBroadphaseAfterEvents()
                restoreMotion(st)
                bFallbacks++
                dropped++; lastDrop = why; stale = true; staleWhy = UPLOAD_DROPPED; return false
            }
            // Событие посреди тика (разрыв, раздавливание, гибель, пробой, удар по спящему): подшаги до него — с карты, тик
            // дальше — у Kotlin. Остальные причины (места не хватило, липучка, кость у рамки) — тик целиком у Kotlin.
            if (physicsEventOnly(g, c)) {
                // С чётного подшага: список пар касаний обновляется на чётных подшагах, а на нечётном берётся с прошлого —
                // Kotlin продолжает тик с той же фазы обновления, что у тика целиком (с нечётного разошлись бы биты).
                val s = g.firstErrStep()
                val from = s - s % 2
                if (from > 0 && midTick(world, st, g, c, input, joints, fast, from)) {
                    timeMid += System.nanoTime() - tAfter; timeMidAll += System.nanoTime() - tAfter; return true
                }
            }
            // Тик целиком считает Kotlin от начала тика: широкая фаза — из снимка карты на начало тика (кусок 29).
            st.importDeviceBroadphase({ g.broadphase.state(fromSnapshot = true) }, valid = false)
            dropped++; lastDrop = why; stale = true; staleWhy = UPLOAD_DROPPED; return false
        }
        accept(st, g)
        val tAccepted = System.nanoTime()
        // Вариант Б: событие последнего подшага сменило контур после последнего обновления пар — у Kotlin признаки широкой
        // фазы остаются сброшенными, первое обновление следующего тика — полное (как у Kotlin после такого разрыва).
        st.finishDeviceTick(c.sweepBackwards, broadphaseStale = lastEventStep == SUBSTEPS - 1)
        if (bookkept) bTicks++
        timeAccept += tAccepted - tAfter; timeTail += System.nanoTime() - tAccepted
        timeAcceptAll += tAccepted - tAfter; timeTailAll += System.nanoTime() - tAccepted
        deviceTicks++
        return true
    }

    // Время по частям (нс, только для отчёта): заливки мира, входы тика, тик карты, приём итога, конец тика у процессора, тики
    // с событием посреди тика (заливка заново, карта до события, Kotlin дальше). Считается с [resetTimes].
    private var timeUpload = 0L; private var uploadsTimed = 0L; private var timedTicks = 0L
    private var timeIn = 0L; private var timeGpu = 0L; private var timeAccept = 0L; private var timeTail = 0L; private var timeMid = 0L
    private var timeFirst = 0L; private var firstTicks = 0L; private var timeCapture = 0L; private var captureTicks = 0L
    private var timeFirstKept = 0L; private var firstKeptTicks = 0L
    private var midTimed = 0L

    /**
     * Время по частям с начала работы (нс, только для замеров): заливки, входы тика, тик карты, приём итога, конец тика у
     * процессора, тики с событием посреди тика; разность двух снимков — цена тиков между ними (стенд событий, CudaEventBench).
     * Последнее — из тика карты: подготовка графа (вход тика, сверка графа, запись заново; CudaTick.graphPrepNs).
     */
    fun partsNs(): LongArray = longArrayOf(timeUploadAll, timeInAll, timeGpuAll, timeAcceptAll, timeTailAll, timeMidAll,
        chain?.graphPrepNs ?: 0L)
    private var timeUploadAll = 0L; private var timeInAll = 0L; private var timeGpuAll = 0L
    private var timeAcceptAll = 0L; private var timeTailAll = 0L; private var timeMidAll = 0L

    /** Начать замер времени по частям заново (после разогрева: первая заливка и запись графа — разовая цена). */
    fun resetTimes() {
        timeUpload = 0L; uploadsTimed = 0L; timedTicks = 0L
        timeIn = 0L; timeGpu = 0L; timeAccept = 0L; timeTail = 0L; timeMid = 0L
        timeFirst = 0L; firstTicks = 0L; timeCapture = 0L; captureTicks = 0L; timeFirstKept = 0L; firstKeptTicks = 0L
        midParts.fill(0L); midTimed = midTicks
    }

    /** Время устройства по частям, мс на тик (в среднем за тики с [resetTimes]); заливки и события — ещё и мс на одно. */
    fun timeReport(): String {
        val ticks = maxOf(1L, timedTicks).toDouble()
        fun ms(ns: Long) = "%.2f".format(ns / 1e6 / ticks)
        fun each(ns: Long, k: Long) = "%.1f".format(ns / 1e6 / maxOf(1L, k))
        val mids = midTicks - midTimed
        val exportAll = maxOf(exportSeen, chain?.exportNs ?: 0L)
        // Заливка по частям во всех заливках (с первой): выгрузка у Kotlin / копия на карту, мс на одну.
        val ex = chain?.exportParts ?: exportPartsSeen; val up = chain?.uploadNs ?: uploadPartsSeen
        val parts = UPLOAD_PARTS.indices.joinToString(", ") { "${UPLOAD_PARTS[it]} ${each(ex[it], uploads)}/${each(up[it], uploads)}" }
        val bytes = gpu?.uploadBytes ?: bytesSeen
        // Планы шагов по наборам (кусок 28): взяты из кэша прошлой выгрузки / посчитаны заново, по всем стадиям.
        val steps = chain?.exportCache?.let { longArrayOf(it.reused, it.built) } ?: stepsSeen
        return "заливки ${ms(timeUpload)} ($uploadsTimed шт. по ${each(timeUpload, uploadsTimed)} мс; выгрузка у Kotlin во всех " +
            "${uploads} заливках в среднем ${each(exportAll, uploads)} мс; по частям выгрузка/копия: $parts; на карту залито " +
            "%.1f МБ, сверено и не залито %.1f МБ; ".format(bytes[0] / 1e6, bytes[1] / 1e6) +
            "наборов в планах шагов из кэша ${steps[0]}, заново ${steps[1]}), входы ${ms(timeIn)}, " +
            "тик карты ${ms(timeGpu)} (из них первые после заливки: с записью графа $firstTicks шт. по ${each(timeFirst, firstTicks)} " +
            "мс, сверенным графом $firstKeptTicks шт. по ${each(timeFirstKept, firstKeptTicks)} мс; прочие с записью " +
            "графа $captureTicks шт. по ${each(timeCapture, captureTicks)} мс), приём итога ${ms(timeAccept)}, конец тика " +
            "${ms(timeTail)}, события посреди тика ${ms(timeMid)} мс на тик (тиков $timedTicks; событий $mids, на одно: заливка " +
            "${each(midParts[0], mids)}, подшаги карты ${each(midParts[1], mids)}, приём ${each(midParts[2], mids)}, досчёт Kotlin " +
            "${each(midParts[3], mids)} мс)"
    }

    // --- заливка по кускам (задание автора 29.11) ---

    /**
     * Признаки мира, при смене которых заливка — целиком: касания (их массивы на карте заводятся или нет — по ним) и твёрдые
     * кости (вес клеток в кости у Kotlin меняется у всех костей мира, мимо журнала). Остальные постоянные мира (числа среды,
     * пороги, рамка, мягкий старт касаний, порядок обхода) заливка по кускам переписывает и так: структура мира на карте
     * (DeviceWorld) пишется при любой заливке. Прежде их смена шла заливкой по кускам, только если совпадала с другим
     * событием, а одна — целиком (в записи игры 43 раза из 288, почти все — мягкий старт касаний при дорастании).
     */
    private fun layoutFlags(st: BodyState): Int = (if (st.contactsOn) 1 else 0) or (if (st.bonesRigid) 2 else 0)
    private var layoutFlagsSeen = -1

    /** Журнал мира (BodyState.deviceJournal): какие частицы Kotlin задел с прошлой заливки. */
    private val journal = DeviceJournal()
    private val ranges = RefreshRanges()
    /** Сон организмов на момент прошлой заливки: сменившие его — тоже задетые (их тела заново). */
    private var sleepSeen = BooleanArray(0); private var sleepSeenCount = 0; private var sleepNow = BooleanArray(0)
    // Живые тела мира по первой частице: [bodyFirst[k], bodyEnd[k]); отметки задетых в этой заливке (по телу и промежутку).
    private var bodyFirst = IntArray(0); private var bodyEnd = IntArray(0); private var bodyN = 0
    private var bodyMark = IntArray(0); private var gapMark = IntArray(0); private var markStamp = 0

    private fun rememberSleep(st: BodyState) {
        if (sleepSeen.size < st.organismCount) sleepSeen = BooleanArray(st.organismCount + st.organismCount / 4 + 16)
        sleepSeenCount = st.sleepFlagsInto(sleepSeen)
    }

    /**
     * Отрезки заливки по кускам из журнала: частица журнала — всё её тело (частицы, связи, треугольники); частица вне живых
     * тел (удалённое тело) — весь промежуток между живыми телами. Организмы, сменившие сон с прошлой заливки, — тоже в журнал.
     * false — рабочие списки не по телам (linkRangeOf и соседи): тогда заливка целиком.
     */
    private fun buildRanges(world: PhysicsWorld, st: BodyState): Boolean {
        val r = ranges; r.clear()
        val orgs = st.organismCount
        if (sleepNow.size < orgs) sleepNow = BooleanArray(orgs + orgs / 4 + 16)
        st.sleepFlagsInto(sleepNow)
        for (o in 0 until minOf(orgs, sleepSeenCount)) if (sleepNow[o] != sleepSeen[o]) {
            val s = st.organismSpan(o)
            if (s < 0) return false
            journal.range((s ushr 32).toInt(), s.toInt())
        }
        if (journal.all) return false
        buildBodies(world)
        markStamp++
        val n = st.n
        for (k in 0 until journal.rangeCount) {
            var p = journal.ranges[2 * k]; val b = minOf(journal.ranges[2 * k + 1], n)
            while (p < b) {
                val t = bodyAtOrBefore(p)
                if (t >= 0 && p < bodyEnd[t]) {
                    if (bodyMark[t] != markStamp) { bodyMark[t] = markStamp; if (!addBody(st, bodyFirst[t], bodyEnd[t])) return false }
                    p = bodyEnd[t]
                } else {
                    // Промежуток между живыми телами (удалённые тела, они целиком): от конца прежнего живого до следующего.
                    val gap = t + 1
                    val from = if (t >= 0) bodyEnd[t] else 0
                    val to = if (gap < bodyN) bodyFirst[gap] else n
                    if (gapMark[gap] != markStamp) { gapMark[gap] = markStamp; if (!addBody(st, from, to)) return false }
                    p = to
                }
            }
        }
        return true
    }

    private fun addBody(st: BodyState, p0: Int, p1: Int): Boolean {
        if (p1 <= p0) return true
        val r = ranges
        r.particles.add(p0, p1)
        val lr = st.linkRangeOf(p0, p1); if (lr < 0) return false
        r.links.add((lr ushr 32).toInt(), lr.toInt())
        val tr = st.triRangeOf(p0, p1); if (tr < 0) return false
        val t0 = (tr ushr 32).toInt(); val t1 = tr.toInt()
        r.triangles.add(t0, t1)
        if (t1 > t0) { val ir = st.triIdRangeOf(t0, t1); r.triangleIds.add((ir ushr 32).toInt(), ir.toInt()) }
        return true
    }

    /** Живые тела мира по первой частице (номера тел идут по частицам: тело дописывается в конец, уплотнение порядок хранит). */
    private fun buildBodies(world: PhysicsWorld) {
        val ids = world.bodyIds
        if (bodyFirst.size < ids) { bodyFirst = IntArray(ids + 16); bodyEnd = IntArray(ids + 16) }
        bodyN = 0
        for (id in 0 until ids) {
            if (!world.isBodyAlive(id)) continue
            bodyFirst[bodyN] = world.bodyFirst(id); bodyEnd[bodyN] = bodyFirst[bodyN] + world.bodyCount(id); bodyN++
        }
        for (k in 1 until bodyN) check(bodyFirst[k] >= bodyEnd[k - 1]) { "тела мира не по порядку частиц: ${bodyFirst[k]} после ${bodyEnd[k - 1]}" }
        if (bodyMark.size < bodyN) bodyMark = IntArray(bodyN + 16)
        if (gapMark.size < bodyN + 1) gapMark = IntArray(bodyN + 17)
    }

    /** Последнее живое тело, у которого первая частица не больше [p]; −1 — такого нет. */
    private fun bodyAtOrBefore(p: Int): Int {
        var lo = 0; var hi = bodyN - 1; var ans = -1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (bodyFirst[mid] <= p) { ans = mid; lo = mid + 1 } else hi = mid - 1 }
        return ans
    }

    /** Заливок по кускам и переписанных в них наборов — для отчёта. */
    val patches: Long get() = chain?.patches ?: patchesSeen
    private var patchesSeen = 0L
    /** Из них — после тика Kotlin (массивы состояния целиком, CudaTick.patch с resync). */
    val resyncs: Long get() = chain?.resyncs ?: resyncsSeen
    private var resyncsSeen = 0L
    /** Из них — с новым телом (наборы швов у Kotlin сдвинулись, массивы выросли). */
    val grownBodies: Long get() = chain?.grownBodies ?: grownSeen
    private var grownSeen = 0L

    // --- вариант Б (решение автора 29.11: «Вариант Б лучше подходит»; docs/CUDA_PORT.md) ---

    /** Последний подшаг этого тика, после которого Kotlin сделал учёт событий карты (вариант Б), или −1. */
    private var lastEventStep = -1
    /** В этом тике Kotlin будил спящих по удару с карты (кусок 3): мир Kotlin уже не на начале тика. */
    private var wokeThisTick = false
    /** Тиков карты с событиями варианта Б, остановок (подшагов с событиями) в них, событий; тиков, отданных Kotlin после учёта. */
    var bTicks = 0L; private set
    var bHalts = 0L; private set
    var bEvents = 0L; private set
    var bFallbacks = 0L; private set
    /** Время циклов варианта Б (нс, только для отчёта): учёт у Kotlin, заливка посреди тика, подшаги дальше. */
    private val bParts = LongArray(3)

    /**
     * ВАРИАНТ Б: карта стоит после подшага s с событиями (haltAt): события — Kotlin (applyDeviceTears, по возрастанию
     * связи: у карты порядок от атомиков), топология задетых тел — на карту (CudaTick.midPatch), тик дальше с подшага s + 1
     * запусками по одному; и так до конца тика. null — тик на карте досчитан (или карта стоит на флагах без учёта событий —
     * дальше их разберёт [dropReason]); иначе — почему досчитать нельзя (тогда тик за Kotlin).
     */
    private fun eventsB(world: PhysicsWorld, st: BodyState, g: CudaSubstep, c: CudaTick, fast: Boolean, firstHalt: Int): String? {
        var raw = firstHalt
        while (true) {
            if (raw == 0) return null
            val s = CudaTick.haltStep(raw)
            // Флаги (нехватка места, порванная липучка, …) — тик не карты; события того же подшага Kotlin не берёт.
            if (g.errors() != 0 || c.overflow()) return null
            if (CudaTick.haltWake(raw)) {
                // Удар по спящему (кусок 3): карта стоит сразу после сборки касаний подшага s. Kotlin будит спящих (точно,
                // как noteSleepContacts и applyWakeRequests), карта готовит касания подшага заново и идёт дальше. События
                // пределов этого подшага (если были) ждут в списке до его конца.
                val sleepers = g.readWakes() ?: return "пробуждений подшага больше места на карте"
                g.clearWakes()
                val t = System.nanoTime()
                c.haltedAfterPrepare(s)
                st.deviceBroadphaseThisTick()
                st.deviceCellScaleLerpAt(s)
                wakeRuns.clear()
                st.applyDeviceWakes(sleepers, sleepers.size, wakeRuns)
                bHalts++; bWakes++; wokeThisTick = true
                val t2 = System.nanoTime(); bParts[0] += t2 - t
                if (!buildRanges(world, st) || !c.midPatch(st, ranges, null, wakeRuns)) return "заливка посреди тика не удалась"
                journal.clear()
                val t3 = System.nanoTime(); bParts[1] += t3 - t2
                c.resume(s, fast, fromPairs = true)
                bParts[2] += System.nanoTime() - t3
                raw = c.takeHalt()
                continue
            }
            val ev = g.readEvents() ?: return "событий подшага больше места на карте"
            if (ev.isEmpty()) return "карта встала без событий и флагов"
            g.clearEvents()
            // Разрывы пределов (виды 1–5) — по возрастанию связи, гибель касанием — по возрастанию клетки, пробой — список карты.
            var nl = 0; var nk = 0; var pierce = false
            for (code in ev) when (code and 7) { DEVICE_EV_KILL -> nk++; DEVICE_EV_PIERCE -> pierce = true; else -> nl++ }
            val links = IntArray(nl); val kills = IntArray(nk)
            nl = 0; nk = 0
            for (code in ev) when (code and 7) { DEVICE_EV_KILL -> kills[nk++] = code ushr 3; DEVICE_EV_PIERCE -> {}; else -> links[nl++] = code }
            links.sort(); kills.sort()
            var t = System.nanoTime()
            c.haltedAfter(s)
            st.deviceBroadphaseThisTick()
            // Множители, которые ведёт плавность мышц, — на подшаг остановки, как у карты (заливка берёт их от Kotlin).
            st.deviceCellScaleLerpAt(s)
            // Гибель касанием и пробой сдвигают отломки по нынешним положениям и замораживают погибших: положения и скорости
            // карты по телам этих клеток — в мир Kotlin (их числа начала тика — в запас: запасной путь вернёт), назад на карту —
            // эти же тела. Только тела событий, а не весь мир (у миллиона частиц весь мир — 16 МБ на остановку).
            var pa = IntArray(0); var pb = IntArray(0)
            if (pierce) { val p = g.chainPierceNew(); pa = p.first; pb = p.second }
            val motion = nk > 0 || pa.isNotEmpty()
            if (motion) takeMotion(world, st, g, kills, nk, pa, pb)
            // Подшаг последний: среда тика на карте уже прошла, а деление организма даёт новому запас среды родителя — уже
            // нынешний (у Kotlin учёт тоже после среды подшага). Остальное у организмов карта посреди тика не меняет.
            if (s == SUBSTEPS - 1) takeFlows(st, g)
            if (bLog != null) bLog!!.add("$s:" + (links.joinToString(",") + "|" + kills.joinToString(",") + "|" + (if (pierce) "p" else "")))
            st.applyDeviceTears(links, nl)
            st.applyDeviceKills(kills, nk)
            if (pa.isNotEmpty()) st.applyDevicePierce(pa, pb, pa.size)
            lastEventStep = s; bHalts++; bEvents += ev.size
            var t2 = System.nanoTime(); bParts[0] += t2 - t
            if (!buildRanges(world, st) || !c.midPatch(st, ranges, if (motion) motionRuns else null)) return "заливка посреди тика не удалась"
            journal.clear()
            t = System.nanoTime(); bParts[1] += t - t2
            c.resume(s + 1, fast)
            t2 = System.nanoTime(); bParts[2] += t2 - t
            raw = c.takeHalt()
        }
    }

    /** Разбуженные ударом частицы этой остановки (кусок 3): их учёт импульса и дрожь тика заливка берёт от Kotlin. */
    private val wakeRuns = io.github.some_example_name.physics.IndexRuns()
    /** Остановок тика на ударе по спящему (кусок 3). */
    var bWakes = 0L; private set

    // Положения и скорости Kotlin на начало тика (вариант Б, кусок 2) — по частицам, перенесённым с карты в этом тике:
    // номер и четыре числа; отметка тика у частицы — уже в запасе.
    private var motionSaved = false
    private var savedAt = IntArray(0); private var savedN = 0
    private var savedMotion = FloatArray(0)
    private var savedStamp = IntArray(0); private var stamp = 0
    /** Тела событий этой остановки (их положения и скорости перенесены с карты и вернутся туда же). */
    private val motionRuns = io.github.some_example_name.physics.IndexRuns()

    /**
     * Положения и скорости карты по телам клеток [cells] (гибель касанием) и концов рёбер [pa], [pb] (пробой) — в мир Kotlin;
     * их числа начала тика — в запас (по частице, раз за тик). Тела — [motionRuns].
     */
    private fun takeMotion(world: PhysicsWorld, st: BodyState, g: CudaSubstep, cells: IntArray, nk: Int, pa: IntArray, pb: IntArray) {
        val n = st.n
        if (!motionSaved) { motionSaved = true; savedN = 0; stamp++ }
        if (savedStamp.size < n) { savedStamp = IntArray(n + n / 8); stamp = 1 }
        buildBodies(world)
        motionRuns.clear()
        fun body(v: Int) {
            if (v !in 0 until n) return
            val t = bodyAtOrBefore(v)
            if (t >= 0 && v < bodyEnd[t]) motionRuns.add(bodyFirst[t], bodyEnd[t]) else motionRuns.add(v, v + 1)
        }
        for (k in 0 until nk) body(cells[k])
        for (k in pa.indices) { body(pa[k]); body(pb[k]) }
        motionRuns.forEach { a, b ->
            for (i in a until minOf(b, n)) {
                if (savedStamp[i] == stamp) continue
                savedStamp[i] = stamp
                if (savedN == savedAt.size) { savedAt = savedAt.copyOf(maxOf(256, 2 * savedN)); savedMotion = savedMotion.copyOf(4 * savedAt.size) }
                savedAt[savedN] = i
                savedMotion[4 * savedN] = st.px[i]; savedMotion[4 * savedN + 1] = st.py[i]
                savedMotion[4 * savedN + 2] = st.vx[i]; savedMotion[4 * savedN + 3] = st.vy[i]
                savedN++
            }
        }
        g.readMotionRuns(motionRuns, st.px, st.py, st.vx, st.vy)
        // Эти тела заливка посреди тика берёт от Kotlin (положения и скорости): они и в её отрезках — даже если учёт их не
        // задел (гибель неподвижной клетки Kotlin пропускает).
        motionRuns.forEach { a, b -> journal.range(a, b) }
    }

    /** Запасной путь после учёта (тик целиком у Kotlin): положения, скорости и запас среды — снова на начало тика. */
    private fun restoreMotion(st: BodyState) {
        if (flowsSaved) {
            val m = minOf(savedFlowN, st.flowVX.size)
            System.arraycopy(savedFlowX, 0, st.flowVX, 0, m); System.arraycopy(savedFlowY, 0, st.flowVY, 0, m)
            flowsSaved = false
        }
        if (!motionSaved) return
        for (k in 0 until savedN) {
            val i = savedAt[k]
            st.px[i] = savedMotion[4 * k]; st.py[i] = savedMotion[4 * k + 1]
            st.vx[i] = savedMotion[4 * k + 2]; st.vy[i] = savedMotion[4 * k + 3]
        }
        savedN = 0
        motionSaved = false
    }

    // Запас среды организмов Kotlin на начало тика (вариант Б, событие последнего подшага).
    private var flowsSaved = false
    private var savedFlowX = FloatArray(0); private var savedFlowY = FloatArray(0); private var savedFlowN = 0

    /** Запас среды организмов с карты — в мир Kotlin (после среды последнего подшага); его числа на начало тика — в запас. */
    private fun takeFlows(st: BodyState, g: CudaSubstep) {
        val m = st.organismCount
        if (!flowsSaved) {
            if (savedFlowX.size < m) { savedFlowX = FloatArray(m); savedFlowY = FloatArray(m) }
            System.arraycopy(st.flowVX, 0, savedFlowX, 0, m); System.arraycopy(st.flowVY, 0, savedFlowY, 0, m)
            savedFlowN = m; flowsSaved = true
        }
        g.readFlows(st.flowVX, st.flowVY)
    }

    /**
     * Журнал событий варианта Б по остановкам (только сверка): «подшаг:разрывы|гибель|пробой» — сверка с эталоном
     * (DeferredTears.log) находит первый подшаг, где события разошлись. null — не вести.
     */
    var bLog: MutableList<String>? = null

    /** Тиков, где карта посчитала подшаги до события, а Kotlin — дальше; сумма подшагов карты в них. */
    var midTicks = 0L; private set
    var midSteps = 0L; private set
    /** Подшаг, с которого Kotlin продолжил последний тик с событием посреди тика (-1 — не было). */
    var lastMidStep = -1; private set

    /** Флаги карты — только события топологии (4, 512) и удар по спящему (2048), без нехватки места и прочего. */
    private fun physicsEventOnly(g: CudaSubstep, c: CudaTick): Boolean {
        val err = g.errors()
        if (err == 0 || (err and EVENT_FLAGS.inv()) != 0 || c.overflow() || g.jointTorn().isNotEmpty()) return false
        for (b in g.readBoneHits()) if (b.toInt() != 0) return false
        return true
    }

    /**
     * Тик с событием на подшаге [s]: мир заново от начала тика (Kotlin его не трогал), карта считает начало тика и подшаги
     * 0 until s — они без событий, — итог и учёт импульса уходят в мир Kotlin, и он продолжает тик с подшага s
     * (resumeDeviceTick). false — на карте и до s что-то не так: тик целиком у Kotlin.
     */
    private fun midTick(world: PhysicsWorld, st: BodyState, g: CudaSubstep, c: CudaTick, input: TickInputExport,
                        joints: JointsExport, fast: Boolean, s: Int): Boolean {
        val t0 = System.nanoTime()
        // Заливка от начала тика: широкая фаза — снимок карты на начало тика (кусок 29), как её держал бы Kotlin; держит её
        // карта — откат к снимку на самой карте (кусок 30), иначе переносить нечего.
        val keep = st.deviceKeepsBroadphase()
        if (keep) bpRestored++ else st.importDeviceBroadphase({ g.broadphase.state(fromSnapshot = true) }, valid = false)
        // Мир Kotlin — на начало тика, и с прошлой заливки (в начале этого тика) он не менялся: заново только массивы, которые
        // карта ведёт сама (их числа у карты — после тика с событием), — заливка по кускам с resync (29.11), а не целиком.
        if (layoutFlags(st) == layoutFlagsSeen && !journal.all && c.patchable(st) && buildRanges(world, st)) {
            c.patch(st, ranges, resync = true, keep = keep, restore = true)
        } else c.start(st, keep, restore = true)
        uploads++; uploadWhy[UPLOAD_MID_START]++
        stale = true; staleWhy = UPLOAD_MID
        val t1 = System.nanoTime()
        c.tickTo(input, joints, fast, s)
        if (g.errors() != 0 || c.overflow()) return false
        val t2 = System.nanoTime()
        accept(st, g)
        acceptMomentum(st, g)
        // Kotlin продолжает с подшага s: широкая фаза — с карты на этом подшаге (карта уже обновляла пары в этом тике).
        st.importDeviceBroadphaseMidTick { g.broadphase.state(fromSnapshot = false) }
        val t3 = System.nanoTime()
        st.resumeDeviceTick(s, c.sweepBackwards)
        val t4 = System.nanoTime()
        midParts[0] += t1 - t0; midParts[1] += t2 - t1; midParts[2] += t3 - t2; midParts[3] += t4 - t3
        midTicks++; midSteps += s; lastMidStep = s
        return true
    }

    // Тики с событием посреди тика по частям (нс, только для отчёта): заливка, подшаги карты, приём итога и учёта импульса,
    // досчёт тика Kotlin.
    private val midParts = LongArray(4)

    /** Учёт импульса посреди тика с карты: корни групп (наименьшая частица группы), цели, опора. */
    private fun acceptMomentum(st: BodyState, g: CudaSubstep) {
        if (!st.cancelSpinOn) return
        val n = st.n
        val bx = FloatArray(n); val by = FloatArray(n)
        val tx = DoubleArray(n); val ty = DoubleArray(n); val tl = DoubleArray(n)
        g.readMomentum(bx, by, tx, ty, tl)
        val blk = g.readBlocked()
        val parent = IntArray(n)
        g.readParent(parent)
        val root = IntArray(n) { i ->
            var r = i; var steps = 0
            while (r in 0 until n && parent[r] != r && steps++ < n) r = parent[r]
            if (r in 0 until n) r else i
        }
        st.acceptDeviceMomentum(root, tx, ty, tl, BooleanArray(n) { blk[it].toInt() != 0 })
    }

    /** Почему тик карты отбрасывается, или null. */
    private fun dropReason(g: CudaSubstep, c: CudaTick): String? {
        val err = g.errors()
        if (err != 0) return "флаги карты $err"
        if (c.overflow()) return "нехватка места широкой фазы"
        if (g.jointTorn().isNotEmpty()) return "порвана липучка"
        for (b in g.readBoneHits()) if (b.toInt() != 0) return "кость у рамки мира"
        return null
    }

    /** Итог принятого тика — в массивы мира (DeviceTickSink, acceptDeviceDrag). */
    private fun accept(st: BodyState, g: CudaSubstep) {
        val s = st.deviceTickSink()
        val n = s.n
        g.readPositions(s.px, s.py); g.readPrev(s.prevX, s.prevY); g.readVelocities(s.vx, s.vy)
        val ic = g.readInContact()
        for (i in 0 until n) s.inContact[i] = ic[i].toInt() != 0
        g.readConRest(s.conRest); g.readTriRest2(s.triRestArea2)
        val (ch, th) = g.plasticHolds()
        System.arraycopy(ch, 0, s.conHold, 0, ch.size); System.arraycopy(th, 0, s.triHold, 0, th.size)
        g.readConCellScale(s.conCellScale); g.readTriCellScale(s.triCellScale); g.readMuscleScale(s.muscleScaleOf)
        val m = g.e.drag.organismCount
        val jx = FloatArray(n); val jy = FloatArray(n); val ax = FloatArray(n); val ay = FloatArray(n)
        val drift = FloatArray(m); val fx = FloatArray(m); val fy = FloatArray(m); val cx = FloatArray(m); val cy = FloatArray(m)
        g.readDrag(jx, jy, ax, ay, drift, fx, fy, cx, cy)
        st.acceptDeviceDrag(jx, jy, ax, ay, drift, fx, fy, cx, cy)
        val p = s.pressure
        if (p != null && !g.readPressure(p, s.pressureN)) { p.fill(0.0f); s.pressureN?.fill(0) }
    }

    private fun open(): CudaSubstep {
        val t = Thread.currentThread()
        val d = cu
        if (d == null) {
            val ptx = CudaDriver::class.java.getResource("/cuda/substep.ptx")?.readText()
                ?: error("нет substep.ptx: сначала :physics-cuda:compileCudaKernels")
            val nd = CudaDriver.open()
            cu = nd
            dev = nd.device(0)
            nd.usePrimaryContext(dev)
            thread = t
            val sub = CudaSubstep(nd, ptx)
            sub.eventsOn = eventsOn
            gpu = sub
            chain = CudaTick(sub, DT / SUBSTEPS).also { it.resumeAll = resumeAll }
        } else if (thread !== t) {
            d.usePrimaryContext(dev)
            thread = t
        }
        return gpu!!
    }

    /** Время выгрузок у Kotlin во всех заливках (нс) — копия CudaTick.exportNs, чтобы отчёт читался и после [close]. */
    private var exportSeen = 0L
    // Копии частей заливки и счётчиков графов цепочки (CudaTick) — чтобы отчёт читался и после [close].
    private var exportPartsSeen = LongArray(UPLOAD_PARTS.size); private var uploadPartsSeen = LongArray(UPLOAD_PARTS.size)
    private var graphsSeen = LongArray(5)
    private var bytesSeen = LongArray(2)
    private var stepsSeen = LongArray(2)

    /** Сверки графов тика после заливок: годен как есть, поправлен (узлов), негоден, записей всего. */
    private fun graphCounts(): LongArray = chain?.let { longArrayOf(it.graphsKept, it.graphsUpdated, it.nodesUpdated, it.graphsStale, it.captures) }
        ?: graphsSeen

    /**
     * Широкая фаза мира, которую держит карта, — обратно в Kotlin (кусок 29–30): карта уходит ([close]) или берёт другой мир.
     * Без этого Kotlin повёл бы её дальше по своим прежним данным с годными признаками.
     */
    private fun releaseBroadphase() {
        val w = lastWorld ?: return
        val g = gpu ?: return
        if (!w.state.broadphaseOnDevice()) return
        open()
        w.state.importDeviceBroadphase({ g.broadphase.state(fromSnapshot = false) }, valid = false)
    }

    /** Заливок, при которых широкая фаза осталась на карте; тиков с событием посреди тика, где она откатилась к снимку там же. */
    var bpKept = 0L; private set
    var bpRestored = 0L; private set

    override fun close() {
        releaseBroadphase()
        chain?.let {
            exportSeen = it.exportNs; exportPartsSeen = it.exportParts.copyOf(); uploadPartsSeen = it.uploadNs.copyOf()
            patchesSeen = it.patches; resyncsSeen = it.resyncs; grownSeen = it.grownBodies
            graphsSeen = graphCounts()
            stepsSeen = longArrayOf(it.exportCache.reused, it.exportCache.built)
        }
        gpu?.let { bytesSeen = it.uploadBytes }
        chain?.close(); chain = null
        gpu?.close(); gpu = null
        cu?.close(); cu = null
        stale = true
    }

    /** Счётчики одной строкой: тики карты, отброшенные, заливки, отказы по причинам. */
    override fun report(): String {
        val g = graphCounts()
        return "на карте $deviceTicks, с событием посреди тика $midTicks" +
        (if (midTicks > 0) " (подшагов карты в них в среднем %.1f)".format(midSteps.toDouble() / midTicks) else "") +
        ", отброшено $dropped${if (dropped > 0) " (последний: $lastDrop)" else ""}, " +
        "заливок $uploads, из них по кускам $patches (после тика Kotlin $resyncs, с новым телом $grownBodies) (" +
            UPLOAD_NAMES.indices.filter { uploadWhy[it] > 0 }
            .joinToString(", ") { "${UPLOAD_NAMES[it]} ${uploadWhy[it]}" } + "; сверки графов тика после заливки: годен как есть " +
        "${g[0]}, поправлен ${g[1]} (узлов ${g[2]}), негоден ${g[3]}; записей графа всего ${g[4]}; широкая фаза осталась на " +
        "карте $bpKept, откачена к снимку там же $bpRestored), отказов " +
        (1 until refusals.size).filter { refusals[it] > 0 }
            .joinToString(", ") { "${DEVICE_REFUSALS[it]} ${refusals[it]}" }.ifEmpty { "нет" } +
        (if (eventsOn) "; вариант Б: тиков с событиями на карте $bTicks, остановок $bHalts (из них на ударе по спящему $bWakes), событий $bEvents, отдано Kotlin " +
            "после учёта $bFallbacks; на остановку: учёт %.2f мс, заливка посреди тика %.2f мс, подшаги дальше %.2f мс"
                .format(bParts[0] / 1e6 / maxOf(1L, bHalts), bParts[1] / 1e6 / maxOf(1L, bHalts), bParts[2] / 1e6 / maxOf(1L, bHalts)) +
            (chain?.let { c -> " (заливка по частям выгрузка/копия: " + UPLOAD_PARTS.indices.joinToString(", ") {
                "${UPLOAD_PARTS[it]} %.2f/%.2f".format(c.midExportNs[it] / 1e6 / maxOf(1L, bHalts), c.midUploadNs[it] / 1e6 / maxOf(1L, bHalts))
            } + ")" } ?: "")
        else "") +
        "; время: " + timeReport()
    }

    /** Время варианта Б по частям (нс с начала): учёт у Kotlin, заливка посреди тика, подшаги дальше. */
    fun eventsBNs(): LongArray = bParts.copyOf()

    companion object {
        // Причины заливки (report): мир устарел — первая, после отказа, после отброшенного тика, после события посреди тика;
        // иначе — что сменилось: число частиц, топология, сон, материал/мышь (deviceVersion), постоянные мира; и заливка в
        // начале тика с событием посреди тика.
        const val UPLOAD_FIRST = 0
        const val UPLOAD_REFUSED = 1
        const val UPLOAD_DROPPED = 2
        const val UPLOAD_MID = 3
        const val UPLOAD_COUNT = 4
        const val UPLOAD_STRUCTURE = 5
        const val UPLOAD_SLEEP = 6
        const val UPLOAD_VERSION = 7
        const val UPLOAD_CONSTANTS = 8
        const val UPLOAD_MID_START = 9
        const val UPLOAD_BROADPHASE = 10
        val UPLOAD_NAMES = arrayOf("первая", "после отказа", "после отброшенного тика", "после события посреди тика",
            "число частиц", "топология", "сон", "материал или мышь", "постоянные мира", "начало тика с событием",
            "широкая фаза сброшена без события")
        /** Части заливки (CudaTick.exportParts, uploadNs). */
        val UPLOAD_PARTS = arrayOf("мир", "широкая фаза", "касания", "пластичность и сон")
        /** Флаги карты — события физики: топология (ERR_EVENT 4, ERR_CONTACT_EVENT 512) и удар по спящему (2048). */
        private const val EVENT_FLAGS = 4 or 512 or 2048

        /** Версия драйвера CUDA числом cuDriverGetVersion (12090) — строкой «12.9». */
        fun cudaVersion(v: Int): String = "${v / 1000}.${(v % 1000) / 10}"

        /** Карта 0 и драйвер — без устройства тика (для отчёта о баге до первого тика); нет карты — «—». */
        fun cardName(): String = try {
            CudaDriver.open().use { "${it.deviceName(it.device(0))}, драйвер CUDA ${cudaVersion(it.driverVersion)}" }
        } catch (t: Throwable) { "—" }

        /** Есть ли карта NVIDIA с драйвером и ядра в сборке: открыть драйвер и найти устройство 0. */
        fun available(): Boolean = try {
            CudaDriver::class.java.getResource("/cuda/substep.ptx") != null &&
                CudaDriver.open().use { it.device(0); true }
        } catch (t: Throwable) { false }
    }
}
