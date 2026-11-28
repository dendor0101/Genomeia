package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.JointsExport
import io.github.some_example_name.physics.SLOW_CONSTRAINT_PERIOD
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.TickInputExport
import io.github.some_example_name.physics.exportContactPairs
import io.github.some_example_name.physics.exportContactPrepare
import io.github.some_example_name.physics.exportContacts
import io.github.some_example_name.physics.exportPlastic
import io.github.some_example_name.physics.exportSleepWake
import io.github.some_example_name.physics.exportSubstep
import io.github.some_example_name.physics.momentumSnapshot

/**
 * ТИК ЦЕЛИКОМ НА КАРТЕ ОДНОЙ ЦЕПОЧКОЙ (этап 2, кусок 7, CUDA_PORT.md).
 *
 * Мир заливается один раз ([start]): частицы и стадии, широкая фаза и касания (они дальше живут на карте), пластичность.
 * Каждый тик ([tick]) карта получает с процессора только входы тика — мышцы, дорастание, липучки (их считает
 * PhysicsWorld.stepInputs) — и считает тик как solveTick: давление касаний тика с нуля, положения для среды, учёт импульса
 * с липучками; SUBSTEPS подшагов — плавность мышц и роста, обход блоков (липучки и общий предел), касания (широкая фаза на
 * чётном подшаге, CCD, пробой, сборка, учёт импульса, решение с упорами), ориентация контура, скорости с отскоком, на
 * последнем — вязкость, среда, снятие импульса; затем пластичность. Внутри тика хост ничего не читает: запуски — на место,
 * счётчики — на карте. После тика вызывающий смотрит флаги ([CudaSubstep.errors], [overflow]).
 *
 * Чего цепочка не делает — тогда тик за Kotlin, а мир заливается заново: события топологии (гибель, пробой, разрыв,
 * раздавливание — флаги карты; рождение), сон, тяга мышью, кость у рамки мира. Острова цепочке не нужны: биты те же.
 * Стадии конца тика, которые без событий меняют только свои счётчики (ловушки, складки, вывернутые треугольники, лопание от
 * давления — burstByPressure, removePersistentInversions), — у Kotlin: это решение «событие или нет», этап 3.
 */
class CudaTick(private val gpu: CudaSubstep, private val h: Float) {
    private var backwards = false

    /** Направление обхода связей после последнего подшага (у Kotlin — BodyState.sweepBackwards). */
    val sweepBackwards: Boolean get() = backwards
    private var contacts = false
    private var firstUpdate = true
    private var firstFull = false
    private var firstStatic = false
    private var alwaysFull = false

    /** Залить мир [st] (между тиками: после тика Kotlin или в начале). */
    fun start(st: BodyState) {
        dropGraph()
        ticksSinceStart = 0
        var t = System.nanoTime() // время — только для отчёта (exportNs), на логику не влияет
        val ex = st.exportSubstep(h); val blocked = st.momentumSnapshot().blocked
        exportNs += System.nanoTime() - t
        gpu.upload(ex, blocked)
        backwards = st.sweepBackwards
        contacts = st.contactsOn && st.contacts != null
        if (contacts) {
            t = System.nanoTime()
            val px = st.exportContactPairs()
            exportNs += System.nanoTime() - t
            gpu.limitFixedTo(px.verts)
            gpu.broadphase.upload(px, resident = true)
            t = System.nanoTime()
            val cx = st.exportContacts(chain = true); val prepare = st.exportContactPrepare(chain = true)
            exportNs += System.nanoTime() - t
            gpu.contactUpload(cx, prepare, gpu.broadphase)
            gpu.chainStart()
            firstUpdate = true; firstFull = px.full; firstStatic = px.staticRebuild; alwaysFull = px.alwaysFull
        }
        t = System.nanoTime()
        val plastic = st.exportPlastic()
        exportNs += System.nanoTime() - t
        gpu.plasticUpload(plastic)
        t = System.nanoTime()
        val sleepWake = st.exportSleepWake()
        exportNs += System.nanoTime() - t
        gpu.sleepUpload(sleepWake)
    }

    /** Время выгрузок мира у Kotlin во всех заливках (нс, для отчёта о цене заливки: остальное — копирование на карту). */
    var exportNs = 0L; private set

    /**
     * Тик на карте: [input] и [joints] — входы тика с процессора (после stepInputs), [fastAllowed] — быстрый проход
     * скоростей допущен (velocityFastAllowed: без мыши, хватки и гравитации — на весь тик).
     */
    fun tick(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean) {
        beginTick(input, joints)
        body(fastAllowed)
        ticksSinceStart++
    }

    /** Тик без входов: всё, что после заливки входов тика (это и записывает граф). */
    private fun body(fastAllowed: Boolean) {
        gpu.chainTickBegin()
        gpu.tickBegin()
        gpu.momentumBegin()
        for (step in 0 until SUBSTEPS) {
            blocks(step); pairs(step); prepare(step); solve(); velocities(step, fastAllowed); cancel(step)
            gpu.markErrAt(step)
        }
        endTick()
    }

    /**
     * Начало тика и подшаги 0 until [steps] запусками по одному (без конца тика): тик дальше — у Kotlin с подшага [steps]
     * (событие посреди тика, DeviceTick.resumeDeviceTick). Мир залит заново ([start]) от начала тика.
     */
    fun tickTo(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean, steps: Int) {
        beginTick(input, joints)
        for (step in 0 until steps) {
            blocks(step); pairs(step); prepare(step); solve(); velocities(step, fastAllowed); cancel(step)
        }
        gpu.driver.streamSync(0L)
    }

    // --- тик графом CUDA ---

    /** Тиков с последней заливки ([start]): 0 — следующий тик идёт запусками по одному. */
    var ticksSinceStart = 0; private set
    /** Сколько раз граф тика записывался заново (для отчёта о цене). */
    var captures = 0L; private set
    private var gStream = 0L
    private var gGraph = 0L
    private var gExec = 0L
    private var gKey = ""

    /**
     * Тот же тик, что [tick], но его запуски записаны графом CUDA один раз и дальше проигрываются целиком: у каждого
     * запуска на Windows своя цена, а их ~150 на подшаг (замер 28.11: 100 тыс. частиц — 50 мс на тик запусками по одному).
     * Первый тик после заливки идёт запусками по одному (в нём первая перестройка пар может быть полной, флаги широкой фазы
     * переписываются с хоста); граф записывается заново, если сменились число липучек или быстрый проход. Входы тика
     * заливаются до графа, после графа — ожидание его конца (раз в тик: следующие входы перепишут то, что он читает).
     */
    fun tickGraph(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean) {
        // Ждать — только поток по умолчанию (там первый тик и вход тика), а не весь контекст: у других миров карты (этап 4,
        // CudaWorlds) в том же контексте идут свои графы, и ожидание контекста ставило бы миры в очередь.
        if (ticksSinceStart == 0) { tick(input, joints, fastAllowed); gpu.driver.streamSync(0L); return }
        val cu = gpu.driver
        gpu.tickInput(input); gpu.joints(joints)
        cu.streamSync(0L) // заливка и ядро входа тика (поток по умолчанию) — до графа на своём потоке
        val key = "${joints.a.size}|$fastAllowed"
        if (gExec == 0L || key != gKey) {
            dropGraph()
            if (gStream == 0L) gStream = cu.streamCreate()
            gpu.lerpsFixed = true
            cu.stream = gStream
            cu.beginCapture(gStream)
            try { body(fastAllowed) } finally { gGraph = cu.endCapture(gStream); cu.stream = 0L; gpu.lerpsFixed = false }
            gExec = cu.graphInstantiate(gGraph); gKey = key
            captures++
        }
        cu.graphLaunch(gExec, gStream)
        cu.streamSync(gStream)
        ticksSinceStart++
    }

    /** Время [ticks] тиков графом по событиям карты на потоке графа (вместе с заливкой входов), мс на тик. */
    fun timedGraph(ticks: Int, input: TickInputExport, joints: JointsExport, fastAllowed: Boolean): Double {
        val cu = gpu.driver
        tickGraph(input, joints, fastAllowed) // граф записан
        val s = gStream
        val a = cu.event(); val b = cu.event()
        try {
            cu.stream = s; cu.record(a); cu.stream = 0L
            repeat(ticks) { tickGraph(input, joints, fastAllowed) }
            cu.stream = s; cu.record(b); cu.stream = 0L
            cu.waitEvent(b)
            return cu.elapsedMs(a, b).toDouble() / ticks
        } finally { cu.destroyEvent(a); cu.destroyEvent(b) }
    }

    private fun dropGraph() {
        val cu = gpu.driver
        cu.graphExecDestroy(gExec); cu.graphDestroy(gGraph)
        gExec = 0L; gGraph = 0L; gKey = ""
    }

    /** Освободить поток и граф. */
    fun close() { dropGraph(); gpu.driver.streamDestroy(gStream); gStream = 0L }

    // Части тика по порядку solveTick — отдельно, чтобы сверка могла звать их в точках ловушки Kotlin внутри подшага.

    /** Начало тика: входы, давление касаний тика с нуля, положения для среды, учёт импульса с липучками. */
    fun beginTick(input: TickInputExport, joints: JointsExport) {
        gpu.tickInput(input)
        gpu.joints(joints)
        gpu.chainTickBegin()
        gpu.tickBegin()
        gpu.momentumBegin()
    }

    /** Подшаг: плавность мышц и роста, обход блоков (с липучками и общим пределом). */
    fun blocks(step: Int) {
        gpu.substepLerps(step)
        backwards = !backwards
        gpu.iteration(backwards, step % SLOW_CONSTRAINT_PERIOD == 0)
    }

    private var updateNow = false

    /** Подшаг: список пар — на чётных подшагах (без событий контур тот же); первая перестройка — как решил Kotlin. */
    fun pairs(step: Int) {
        updateNow = false
        if (!contacts) return
        updateNow = step % 2 == 0
        val full = if (firstUpdate) firstFull else alwaysFull
        val static = firstUpdate && firstStatic
        if (updateNow) firstUpdate = false
        gpu.chainPairs(updateNow, full, static)
    }

    /** Подшаг: CCD, пробой, сборка касаний, учёт импульса. */
    fun prepare(step: Int) { if (contacts) gpu.chainPrepare(updateNow) }

    /** Подшаг: решение касаний с упорами, события. */
    fun solve() { if (contacts) gpu.chainSolve() }

    /** Подшаг: ориентация контура, скорости с отскоком; на последнем — вязкость и среда. */
    fun velocities(step: Int, fastAllowed: Boolean) {
        val last = step == SUBSTEPS - 1
        gpu.contactStage()
        val fast = fastAllowed && !last
        if (fast) { gpu.chainMarkTouched(); gpu.velocityBegin(true) } else gpu.velocityBegin(false)
        gpu.chainRestitution()
        if (last) { gpu.viscosity(); gpu.normalDrag() }
        if (fast) gpu.velocityEnd(false, onlyTouched = true) else gpu.velocityEnd(last)
    }

    /** Подшаг: на последнем — снятие импульса с потолком скорости. */
    fun cancel(step: Int) { if (step == SUBSTEPS - 1) gpu.momentumCancel() }

    /** Конец тика: пластичность. */
    fun endTick() { gpu.plasticity() }

    /**
     * Тик с замером частей по событиям карты: к [ms] прибавляются начало тика, обход блоков, пары, подготовка касаний,
     * решение касаний, скорости со снятием импульса, конец тика (по всем подшагам). События сами стоят микросекунды.
     */
    fun tickProfiled(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean, ms: DoubleArray) {
        val marks = ArrayList<Pair<Int, Long>>()
        fun mark(part: Int) { marks.add(part to gpu.stamp()) }
        mark(-1)
        beginTick(input, joints); mark(0)
        for (step in 0 until SUBSTEPS) {
            blocks(step); mark(1); pairs(step); mark(2); prepare(step); mark(3); solve(); mark(4)
            velocities(step, fastAllowed); cancel(step); mark(5)
        }
        endTick(); mark(6)
        for (k in 1 until marks.size) ms[marks[k].first] += gpu.elapsed(marks[k - 1].second, marks[k].second).toDouble()
        for ((_, ev) in marks) gpu.dropStamp(ev)
    }

    /** Широкой фазе не хватило места в этом тике (итоги урезаны, тик испорчен). */
    fun overflow(): Boolean = contacts && gpu.broadphase.overflow()

    companion object {
        /**
         * Хэш физики, как часть PhysicsWorld в StateHash (WorldPhysics.hash: FNV по 32-битным словам — число частиц, затем
         * x, y, vx, vy каждой побитово). Начала координат и липучек игры у мира стенда нет — они в хэш не идут.
         */
        fun physicsHash(px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray, n: Int): Long {
            var x = word(-0x340d631b7bdddcdbL, n)
            for (i in 0 until n) {
                x = long(x, px[i].toRawBits().toLong()); x = long(x, py[i].toRawBits().toLong())
                x = long(x, vx[i].toRawBits().toLong()); x = long(x, vy[i].toRawBits().toLong())
            }
            return x
        }

        private const val PRIME = 0x100000001b3L
        private fun byte(h: Long, v: Int): Long = (h xor (v.toLong() and 0xFF)) * PRIME
        private fun int(h: Long, v: Int): Long = byte(byte(byte(byte(h, v), v ushr 8), v ushr 16), v ushr 24)
        private fun word(h: Long, v: Int): Long = (h xor (v.toLong() and 0xFFFFFFFFL)) * PRIME
        private fun long(h: Long, v: Long): Long = int(int(h, v.toInt()), (v ushr 32).toInt())
    }
}
