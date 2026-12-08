package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.ExportGrowth
import io.github.some_example_name.physics.JointsExport
import io.github.some_example_name.physics.PLAN_BENDS
import io.github.some_example_name.physics.PLAN_EDGES
import io.github.some_example_name.physics.PLAN_FLAPS
import io.github.some_example_name.physics.PLAN_ORIENT
import io.github.some_example_name.physics.PLAN_STAGES
import io.github.some_example_name.physics.RefreshRanges
import io.github.some_example_name.physics.SLOW_CONSTRAINT_PERIOD
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.TickInputExport
import io.github.some_example_name.physics.contactRanges
import io.github.some_example_name.physics.contactsPatchable
import io.github.some_example_name.physics.deviceKeepsBroadphase
import io.github.some_example_name.physics.edgeTriangleStarts
import io.github.some_example_name.physics.edgeTriangles
import io.github.some_example_name.physics.exportContactPairs
import io.github.some_example_name.physics.exportContactPairsPatch
import io.github.some_example_name.physics.pairsPatchable
import io.github.some_example_name.physics.exportContactPreparePatch
import io.github.some_example_name.physics.exportContactsPatch
import io.github.some_example_name.physics.exportContactPrepare
import io.github.some_example_name.physics.exportContacts
import io.github.some_example_name.physics.exportPlastic
import io.github.some_example_name.physics.exportPlasticPatch
import io.github.some_example_name.physics.exportSleepWakePatch
import io.github.some_example_name.physics.plasticPatchable
import io.github.some_example_name.physics.exportSleepWake
import io.github.some_example_name.physics.exportSubstep
import io.github.some_example_name.physics.exportSubstepPatch
import io.github.some_example_name.physics.limitList
import io.github.some_example_name.physics.limitVersions
import io.github.some_example_name.physics.momentumBlocked
import io.github.some_example_name.physics.patchableOnto
import io.github.some_example_name.physics.planBuckets
import io.github.some_example_name.physics.planLayout
import io.github.some_example_name.physics.planLayoutVersion
import io.github.some_example_name.physics.planShifts
import io.github.some_example_name.physics.shiftVersions
import io.github.some_example_name.physics.slotCounts
import io.github.some_example_name.physics.stagePlan
import io.github.some_example_name.physics.stageVersions

/**
 * ТИК ЦЕЛИКОМ НА КАРТЕ ОДНОЙ ЦЕПОЧКОЙ (этап 2, кусок 7, docs/CUDA_PORT.md).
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

    /**
     * Залить мир [st] (между тиками: после тика Kotlin или в начале). Записанные графы тика остаются, но до первого запуска
     * после заливки каждый сверяется сухим прогоном (кусок 25, [tickGraph]). [keepBroadphase] — данные широкой фазы держит
     * карта (кусок 30, BodyState.deviceKeepsBroadphase): выгрузка их не несёт, слоты остаются; [restore] — сперва вернуть их
     * к снимку на начало тика (тик с событием посреди тика считается заново с начала).
     */
    fun start(st: BodyState, keepBroadphase: Boolean = false, restore: Boolean = false) {
        val keep = keepBroadphase && st.contactsOn && st.contacts != null
        // Заливка запускает ядра (сортировка широкой фазы и соседи): остановка тика (вариант Б) не должна их гасить.
        gpu.clearHalt()
        // До заливки: та может выделить слоты снимка заново.
        if (keep && restore) gpu.broadphase.restoreSnapshot()
        ticksSinceStart = 0
        // Время — только для отчёта (exportNs, uploadNs), на логику не влияет.
        var t = System.nanoTime()
        val ex = st.exportSubstep(h, exportCache); val blocked = st.momentumBlocked()
        val t2 = System.nanoTime(); exportNs += t2 - t; exportParts[0] += t2 - t
        gpu.upload(ex, blocked)
        uploadEdges(st, null)
        rememberPlans(st)
        t = System.nanoTime(); uploadNs[0] += t - t2
        finishUpload(st, keep, restore, t)
    }

    /**
     * ЗАЛИВКА ПО КУСКАМ (задание автора 29.11: события на карте — инкрементально и локально). Мир на карте — от прошлой
     * заливки; Kotlin поменял между тиками задетые тела — [r] (отрезки частиц, связей, треугольников; их собирает устройство
     * по журналу) — и наборы, сменившие версию (их планы, списки пределов и места изгибов, створок, рёбер контура — здесь).
     * На карту — только это; широкая фаза остаётся на карте (её держит карта, deviceKeepsBroadphase), касания, пластичность и
     * сон — как у [start]. Байты на карте — те же, что дала бы заливка целиком.
     *
     * [resync] — ПОСЛЕ ТИКА KOTLIN (отказ, отброшенный тик, событие посреди тика): массивы, которые карта ведёт сама, —
     * целиком из Kotlin (exportSubstepPatch с resync), топология — так же по журналу; прежде такая заливка шла целиком, а на
     * мире в миллион частиц почти каждый тик за Kotlin (docs/CUDA_PORT.md). [keep] и [restore] — как у [start].
     */
    fun patch(st: BodyState, r: RefreshRanges, resync: Boolean = false, keep: Boolean = st.deviceKeepsBroadphase(),
              restore: Boolean = false) {
        val keepBp = keep && st.contactsOn && st.contacts != null
        gpu.clearHalt()
        if (keepBp && restore) gpu.broadphase.restoreSnapshot()
        ticksSinceStart = 0
        var t = System.nanoTime()
        // Новое тело (29.11): наборы швов у Kotlin сдвинулись — планы на карте и их версии переезжают так же.
        val layoutNow = st.planLayoutVersion()
        if (layoutNow != planLayoutVersion) { shiftPlans(st.planShifts(planLayoutVersion)!!); planLayoutVersion = layoutNow; grownBodies++ }
        updatePlans(st, r)
        // Изгибов, створок, рёбер контура стало меньше — места за новым числом обнуляются, как у выгрузки целиком.
        val counts = st.slotCounts()
        r.bends.add(counts[0], slotCounts[0]); r.flaps.add(counts[1], slotCounts[1]); r.edges.add(counts[2], slotCounts[2])
        slotCounts = counts
        // Массивы, выросшие под новое тело (ExportGrowth): на карту — их отрезки и хвост, прежнее там то же (UploadPool).
        val grow = ExportGrowth(java.util.IdentityHashMap())
        val ex = st.exportSubstepPatch(h, gpu.e, r, exportCache, resync, grow)
        val t2 = System.nanoTime(); exportNs += t2 - t; exportParts[0] += t2 - t
        if (PATCH_CHECK) {
            val full = st.exportSubstep(h)
            (patchMismatch(ex, full) ?: if (resync) stateMismatch(ex, full) else null)
                ?.let { error("заливка по кускам${if (resync) " после тика Kotlin" else ""} разошлась с выгрузкой целиком: $it") }
        }
        gpu.grownFrom = grow.map
        try {
            gpu.upload(ex, st.momentumBlocked(), r, resync)
            uploadEdges(st, r)
            t = System.nanoTime(); uploadNs[0] += t - t2
            finishUpload(st, keep = keepBp, restore = restore, t0 = t, r = r, resync = resync, grow = grow)
        } finally { gpu.grownFrom = null }
        patches++
        if (resync) resyncs++
    }

    /** Заливок по кускам с новым телом (сдвиг наборов швов у Kotlin, 29.11) — для отчёта. */
    var grownBodies = 0L; private set

    /** Рёбра для гибели на карте (вариант Б): с каждой заливкой мира, пока он включён; [r] — отрезки заливки по кускам. */
    private fun uploadEdges(st: BodyState, r: RefreshRanges?) {
        if (gpu.eventsOn) gpu.uploadEdges(st.conEdge, st.conOfEdge, st.conNextForEdge, st.edgeTriangleStarts(), st.edgeTriangles(), r?.links)
    }

    /**
     * ЗАЛИВКА ПОСРЕДИ ТИКА (вариант Б, решение автора 29.11): карта стоит после подшага с событиями, Kotlin сделал их учёт
     * (DeviceTick.applyDeviceTears). На карту — топология задетых тел ([r] по журналу) и наборы с новой версией, как у
     * [patch]; состояние, которое карта ведёт посреди тика (положения, скорости, длины покоя, множители, учёт импульса,
     * давление, рабочая память касаний и широкой фазы), остаётся как есть (UploadPool.midTick) — у Kotlin оно на начало тика.
     * Множители клеток задетых тел — от Kotlin: кольца мышц у концов погибшего ребра (killEdge). Широкая фаза — на карте;
     * следующее обновление пар — сразу, на подшаге s + 1 (контур сменился), полное, как у Kotlin после разрыва
     * (updateSurface сбрасывает её). false — что-то из состояния карты удержать не вышло или мир посреди тика стал другого
     * состава: тик дальше не карты.
     */
    fun midPatch(st: BodyState, r: RefreshRanges, motion: io.github.some_example_name.physics.IndexRuns? = null,
                 wake: io.github.some_example_name.physics.IndexRuns? = null): Boolean {
        if (st.planLayoutVersion() != planLayoutVersion || st.colorOrderOn != planColors || !st.patchableOnto(gpu.e)) return false
        val ex0 = exportParts.copyOf(); val up0 = uploadNs.copyOf()
        try { return midPatchParts(st, r, motion, wake) } finally {
            for (k in 0 until 4) { midExportNs[k] += exportParts[k] - ex0[k]; midUploadNs[k] += uploadNs[k] - up0[k] }
        }
    }

    /**
     * Цена заливок посреди тика по частям (нс с начала, только для отчёта): выгрузка у Kotlin и копия на карту — мир, широкая
     * фаза, касания, пластичность и сон (как [exportParts], [uploadNs], которые они тоже копят).
     */
    val midExportNs = LongArray(4)
    val midUploadNs = LongArray(4)

    private fun midPatchParts(st: BodyState, r: RefreshRanges, motion: io.github.some_example_name.physics.IndexRuns?,
                              wake: io.github.some_example_name.physics.IndexRuns?): Boolean {
        // Гибель касанием и пробой (кусок 2, [motion] — тела событий): их положения и скорости — от Kotlin (перенесены с
        // карты и поправлены учётом). Пробуждение ударом (кусок 3, [wake] — разбуженные частицы): учёт импульса и дрожь тика.
        gpu.forceMotion = motion
        gpu.forceWake = wake
        var t = System.nanoTime()
        updatePlans(st, r)
        val counts = st.slotCounts()
        r.bends.add(counts[0], slotCounts[0]); r.flaps.add(counts[1], slotCounts[1]); r.edges.add(counts[2], slotCounts[2])
        slotCounts = counts
        val grow = ExportGrowth(java.util.IdentityHashMap())
        // Посреди тика вход тика не собирается (он на карте), а кости — прежние, кроме пробуждения (бодрствующие кости другие).
        val ex = st.exportSubstepPatch(h, gpu.e, r, exportCache, false, grow, midTick = true, bonesKept = wake == null)
        // Разбуженный — свой корень группы учёта импульса (admitFrozen); корни выгрузка по кускам не пишет (их ставит начало тика).
        wake?.forEach { a, b -> for (i in a until minOf(b, ex.momentum.parent.size)) ex.momentum.parent[i] = i }
        val blocked = st.momentumBlocked()
        val t2 = System.nanoTime(); exportNs += t2 - t; exportParts[0] += t2 - t
        gpu.grownFrom = grow.map
        gpu.midTick = true
        try {
            gpu.upload(ex, blocked, r)
            t = System.nanoTime(); uploadNs[0] += t - t2
            finishUpload(st, keep = true, restore = false, t0 = t, r = r, grow = grow, mid = true)
        } finally { gpu.grownFrom = null; gpu.midTick = false; gpu.forceMotion = null; gpu.forceWake = null }
        midPatches++
        return gpu.midMissed == 0
    }

    /** Заливок посреди тика (вариант Б) с начала — для отчёта. */
    var midPatches = 0L; private set

    /**
     * Сдвиги наборов (ConstraintBlocks.shiftsSince, по четыре числа на дописанное тело): версии наборов, чьи планы на карте,
     * и сами планы на карте (стадии и пределы длины) переезжают с наборами швов; освободившиеся и новые наборы — без версии
     * (их планы пишет updatePlans).
     */
    private fun shiftPlans(log: IntArray) {
        for (k in 0 until log.size / 4) {
            val oldSeam = log[4 * k]; val oldBuckets = log[4 * k + 1]; val delta = log[4 * k + 2]; val newBuckets = log[4 * k + 3]
            for (s in 0 until PLAN_STAGES) {
                synced[s] = shiftVersions(synced[s]!!, oldSeam, oldBuckets, delta, newBuckets)
                gpu.plans[s].shiftBuckets(oldSeam, oldBuckets, delta, newBuckets)
            }
            syncedLimits = shiftVersions(syncedLimits, oldSeam, oldBuckets, delta, newBuckets)
            gpu.shiftLimits(oldSeam, oldBuckets, delta, newBuckets)
        }
    }

    /** Заливок по кускам с начала; из них после тика Kotlin ([patch] с resync). */
    var patches = 0L; private set
    var resyncs = 0L; private set

    /**
     * Проверка заливки после тика Kotlin (-Dcuda.patchCheck=1): массивы состояния, которые она заливает целиком, — те же, что у
     * выгрузки целиком (положения, скорости, длины покоя, множители, мягкость, волокно, цели дорастания, среда, учёт импульса).
     */
    private fun stateMismatch(p: io.github.some_example_name.physics.SubstepExport,
                              q: io.github.some_example_name.physics.SubstepExport): String? {
        fun f(name: String, a: FloatArray, b: FloatArray): String? {
            if (a.size != b.size) return "$name: длина ${a.size} против ${b.size}"
            for (i in a.indices) if (a[i].toRawBits() != b[i].toRawBits()) return "$name[$i]: ${a[i]} против ${b[i]}"
            return null
        }
        fun d(name: String, a: DoubleArray, b: DoubleArray): String? {
            if (a.size != b.size) return "$name: длина ${a.size} против ${b.size}"
            for (i in a.indices) if (a[i].toRawBits() != b[i].toRawBits()) return "$name[$i]: ${a[i]} против ${b[i]}"
            return null
        }
        fun y(name: String, a: ByteArray, b: ByteArray): String? {
            if (a.size != b.size) return "$name: длина ${a.size} против ${b.size}"
            for (k in a.indices) if (a[k] != b[k]) return "$name[$k]: ${a[k]} против ${b[k]}"
            return null
        }
        return f("px", p.px, q.px) ?: f("py", p.py, q.py) ?: f("prevX", p.prevX, q.prevX) ?: f("prevY", p.prevY, q.prevY)
            ?: f("vx", p.vx, q.vx) ?: f("vy", p.vy, q.vy) ?: y("inContact", p.inContact, q.inContact)
            ?: f("conRest", p.conRest, q.conRest) ?: f("conCellScale", p.conCellScale, q.conCellScale)
            ?: f("conSoftness", p.conSoftness, q.conSoftness) ?: f("conFiberC2", p.conFiberC2, q.conFiberC2)
            ?: f("conGrowTarget", p.conGrowTarget, q.conGrowTarget) ?: f("muscleScaleOf", p.muscleScaleOf, q.muscleScaleOf)
            ?: f("triRest2", p.triRest2, q.triRest2) ?: f("triCellScale", p.triCellScale, q.triCellScale)
            ?: f("triSoftness", p.triSoftness, q.triSoftness) ?: y("triFiberById", p.triFiberById, q.triFiberById)
            ?: f("contactRamp", p.contactRamp, q.contactRamp)
            ?: f("beforeX", p.vel.beforeX, q.vel.beforeX) ?: f("beforeY", p.vel.beforeY, q.vel.beforeY)
            ?: d("targetX", p.vel.targetX, q.vel.targetX) ?: d("targetY", p.vel.targetY, q.vel.targetY)
            ?: d("targetL", p.vel.targetL, q.vel.targetL)
            ?: f("tickJitterX", p.drag.tickJitterX, q.drag.tickJitterX) ?: f("tickJitterY", p.drag.tickJitterY, q.drag.tickJitterY)
            ?: f("sleepAnchorX", p.drag.sleepAnchorX, q.drag.sleepAnchorX) ?: f("sleepAnchorY", p.drag.sleepAnchorY, q.drag.sleepAnchorY)
    }

    /**
     * Проверка заливки по кускам (-Dcuda.patchCheck=1, только сверки): массивы, обновлённые по кускам ([patched]), против
     * выгрузки целиком того же мира ([full]) — побитово, кроме мест, которых не читает ни одно ядро (корни групп, запас мест за
     * числом изгибов, створок и рёбер контура там нули в обоих). null — сошлось, иначе первое расхождение: массив и номер.
     */
    private fun patchMismatch(patched: io.github.some_example_name.physics.SubstepExport,
                              full: io.github.some_example_name.physics.SubstepExport): String? {
        fun f(name: String, a: FloatArray, b: FloatArray, n: Int = minOf(a.size, b.size)): String? {
            for (i in 0 until n) if (a[i].toRawBits() != b[i].toRawBits()) return "$name[$i]: ${a[i]} против ${b[i]}"
            return null
        }
        fun d(name: String, a: DoubleArray, b: DoubleArray): String? {
            for (i in 0 until minOf(a.size, b.size)) if (a[i].toRawBits() != b[i].toRawBits()) return "$name[$i]: ${a[i]} против ${b[i]}"
            return null
        }
        fun i(name: String, a: IntArray, b: IntArray, n: Int = minOf(a.size, b.size)): String? {
            for (k in 0 until n) if (a[k] != b[k]) return "$name[$k]: ${a[k]} против ${b[k]}"
            return null
        }
        fun y(name: String, a: ByteArray, b: ByteArray, n: Int = minOf(a.size, b.size)): String? {
            for (k in 0 until n) if (a[k] != b[k]) return "$name[$k]: ${a[k]} против ${b[k]}"
            return null
        }
        // Только то, что карта сама не пишет (топология, материал, сон, места, планы): массивы состояния (положения, скорости,
        // длины покоя, множители, среда, учёт импульса) у чистых тел копия хоста держит с прошлой заливки, а верные числа —
        // на карте (её тики) и у Kotlin (приём итога): сверять там нечего.
        val p = patched; val q = full
        val bends = minOf(p.bendA.size, q.bendA.size); val flaps = minOf(p.flapA.size, q.flapA.size)
        val edges = minOf(p.drag.boundA.size, q.drag.boundA.size)
        return f("invMass", p.invMass, q.invMass) ?: f("radius", p.radius, q.radius)
            ?: i("boneOf", p.boneOf, q.boneOf) ?: f("contactRadius", p.contactRadius, q.contactRadius)
            ?: f("matchWeight", p.matchWeight, q.matchWeight) ?: f("bodyX", p.bodyX, q.bodyX) ?: f("bodyY", p.bodyY, q.bodyY)
            ?: i("conA", p.conA, q.conA) ?: i("conB", p.conB, q.conB)
            ?: i("conMuscle", p.conMuscle, q.conMuscle) ?: y("conDead", p.conDead, q.conDead) ?: y("conBoundary", p.conBoundary, q.conBoundary)
            ?: y("conTendon", p.conTendon, q.conTendon)
            ?: i("triA", p.triA, q.triA) ?: i("triB", p.triB, q.triB) ?: i("triC", p.triC, q.triC)
            ?: i("triMuscle", p.triMuscle, q.triMuscle) ?: y("triAliveById", p.triAliveById, q.triAliveById) ?: i("triId", p.triId, q.triId)
            ?: i("bendA", p.bendA, q.bendA, bends) ?: i("bendB", p.bendB, q.bendB, bends) ?: f("bendRest", p.bendRest, q.bendRest, bends)
            ?: i("flapA", p.flapA, q.flapA, flaps) ?: i("flapB", p.flapB, q.flapB, flaps) ?: i("flapV", p.flapV, q.flapV, flaps)
            ?: f("flapRest", p.flapRest, q.flapRest, flaps)
            ?: i("boundA", p.drag.boundA, q.drag.boundA, edges) ?: i("boundB", p.drag.boundB, q.drag.boundB, edges)
            ?: i("boundOpp", p.orient.boundOpp, q.orient.boundOpp, edges) ?: y("orientation", p.orient.orientation, q.orient.orientation, edges)
            ?: y("awake", p.vel.awake, q.vel.awake) ?: f("dragScale", p.vel.dragScale, q.vel.dragScale)
            ?: f("cellGrip", p.vel.cellGrip, q.vel.cellGrip) ?: f("cellHomeCompliance", p.vel.cellHomeCompliance, q.vel.cellHomeCompliance)
            ?: f("cellHomeX", p.vel.cellHomeX, q.vel.cellHomeX) ?: f("cellHomeY", p.vel.cellHomeY, q.vel.cellHomeY)
            ?: i("organismOf", p.drag.organismOf, q.drag.organismOf) ?: y("outside", p.momentum.outside, q.momentum.outside)
            ?: planMismatch(q) ?: d("(нет)", DoubleArray(0), DoubleArray(0))
    }

    /** Сверка касаний по кускам ([pc], [pp]) с выгрузкой целиком ([qc], [qp]): то, что карта сама не пишет. */
    private fun contactsMismatch(pc: io.github.some_example_name.physics.ContactExport, pp: io.github.some_example_name.physics.ContactPrepareExport,
                                 qc: io.github.some_example_name.physics.ContactExport, qp: io.github.some_example_name.physics.ContactPrepareExport): String? {
        fun i(name: String, a: IntArray?, b: IntArray?): String? {
            if (a == null || b == null) return if ((a == null) != (b == null)) "$name: есть у одного" else null
            if (a.size != b.size) return "$name: длина ${a.size} против ${b.size}"
            for (k in a.indices) if (a[k] != b[k]) return "$name[$k]: ${a[k]} против ${b[k]}"
            return null
        }
        fun f(name: String, a: FloatArray, b: FloatArray): String? {
            if (a.size != b.size) return "$name: длина ${a.size} против ${b.size}"
            for (k in a.indices) if (a[k].toRawBits() != b[k].toRawBits()) return "$name[$k]: ${a[k]} против ${b[k]}"
            return null
        }
        fun y(name: String, a: ByteArray?, b: ByteArray?): String? {
            if (a == null || b == null) return if ((a == null) != (b == null)) "$name: есть у одного" else null
            if (a.size != b.size) return "$name: длина ${a.size} против ${b.size}"
            for (k in a.indices) if (a[k] != b[k]) return "$name[$k]: ${a[k]} против ${b[k]}"
            return null
        }
        return f("contactRadius", pc.contactRadius, qc.contactRadius) ?: i("orgKey", pc.orgKey, qc.orgKey)
            ?: i("restStart", pp.restStart, qp.restStart) ?: i("restOther", pp.restOther, qp.restOther)
            ?: f("restDist", pp.restDist, qp.restDist) ?: y("restSpacing", pp.restSpacing, qp.restSpacing)
            ?: i("bndStart", pp.bndStart, qp.bndStart) ?: i("bndEnd", pp.bndEnd, qp.bndEnd)
            ?: i("bndOther", pp.bndOther, qp.bndOther) ?: i("bndOpp", pp.bndOpp, qp.bndOpp)
            ?: i("cellGroup", pp.cellGroup, qp.cellGroup) ?: y("noContact", pp.noContact, qp.noContact)
            ?: i("verts", pp.verts, qp.verts)
    }

    /** Планы на карте (по местам) против планов выгрузки целиком [q]: план каждого набора — тот же. */
    /** Сверка широкой фазы по кускам (-Dcuda.patchCheck=1) с выгрузкой целиком (keep): ткань, радиусы, контур и признаки. */
    private fun pairsMismatch(p: io.github.some_example_name.physics.ContactPairsExport,
                              q: io.github.some_example_name.physics.ContactPairsExport): String? {
        fun i(name: String, a: IntArray?, b: IntArray?): String? {
            if (a == null || b == null) return if ((a == null) != (b == null)) "$name: есть у одной" else null
            val n = minOf(a.size, b.size)
            val k = (0 until n).firstOrNull { a[it] != b[it] } ?: return if (a.size < b.size) "$name: длина ${a.size} < ${b.size}" else null
            return "$name[$k] = ${a[k]}, целиком ${b[k]}"
        }
        if (p.full != q.full || p.staticRebuild != q.staticRebuild || p.alwaysFull != q.alwaysFull || p.update != q.update ||
            p.restTouchOn != q.restTouchOn || p.cellSize != q.cellSize || p.bpMargin != q.bpMargin) return "признаки или числа"
        val kr = (0 until minOf(p.contactRadius.size, q.contactRadius.size))
            .firstOrNull { p.contactRadius[it].toRawBits() != q.contactRadius[it].toRawBits() }
        if (kr != null) return "contactRadius[$kr]"
        val kt = (0 until minOf(p.restTouch.size, q.restTouch.size)).firstOrNull { p.restTouch[it] != q.restTouch[it] }
        if (kt != null) return "restTouch[$kt]"
        return i("verts", p.verts, q.verts) ?: i("adjStart", p.adjStart, q.adjStart) ?: i("adjEnd", p.adjEnd, q.adjEnd)
            ?: i("adj", p.adj, q.adj) ?: i("cellGroup", p.cellGroup, q.cellGroup) ?: i("restStart", p.restStart, q.restStart)
            ?: i("restOther", p.restOther, q.restOther)
    }

    private fun planMismatch(q: io.github.some_example_name.physics.SubstepExport): String? {
        val stages = arrayOf(q.links, q.areas, q.bends, q.flaps, q.vel.viscosity, q.drag.edges, q.orient.steps)
        for (s in stages.indices) {
            val e = stages[s]
            for (b in 0 until e.bucketGroup.size - 1) {
                val g0 = e.bucketGroup[b]; val g1 = e.bucketGroup[b + 1]; val base = e.groupStart[g0]
                val lv = IntArray(g1 - g0) { e.groupStart[g0 + it] - base }
                val its = e.items.copyOfRange(base, e.groupStart[g1])
                gpu.plans[s].mismatch(b, lv, its)?.let { return "план стадии $s набора $b: $it" }
            }
        }
        return null
    }

    /**
     * Мир [st] можно залить по кускам поверх прошлой заливки: раскладка планов та же (или с дописанными телами — её сдвиги
     * известны, ConstraintBlocks.shiftsSince), частиц, связей и треугольников не меньше (patchableOnto).
     */
    fun patchable(st: BodyState): Boolean = synced[0] != null && st.planLayout() === planLayout &&
        (st.planLayoutVersion() == planLayoutVersion || st.planShifts(planLayoutVersion) != null) &&
        st.colorOrderOn == planColors && st.patchableOnto(gpu.e)

    // Версии наборов, чьи планы сейчас на карте (по стадиям, PLAN_*; пределы длины — отдельно), и раскладка, к которой они
    // относятся: заливка целиком их запоминает, заливка по кускам переписывает наборы с другой версией.
    private val synced = arrayOfNulls<IntArray>(PLAN_STAGES)
    private var syncedLimits = IntArray(0)
    private var planLayout: Any? = null
    private var planLayoutVersion = -1
    private var planColors = false
    private var slotCounts = IntArray(3)

    private fun rememberPlans(st: BodyState) {
        for (s in 0 until PLAN_STAGES) synced[s] = st.stageVersions(s).copyOf()
        syncedLimits = st.limitVersions().copyOf()
        planLayout = st.planLayout(); planLayoutVersion = st.planLayoutVersion(); planColors = st.colorOrderOn
        slotCounts = st.slotCounts()
    }

    /** Наборы, сменившие версию, — новые планы на свои места; места изгибов, створок и рёбер контура из их планов — в [r]. */
    private fun updatePlans(st: BodyState, r: RefreshRanges) {
        val buckets = st.planBuckets()
        for (s in 0 until PLAN_STAGES) {
            val ver = st.stageVersions(s); val mine = synced[s]!!
            val slots = when (s) { PLAN_BENDS -> r.bends; PLAN_FLAPS -> r.flaps; PLAN_EDGES, PLAN_ORIENT -> r.edges; else -> null }
            for (b in 0 until buckets) {
                if (ver[b] == mine[b]) continue
                val plan = st.stagePlan(s, b, exportCache)
                gpu.setPlan(s, b, plan.first, plan.second)
                mine[b] = ver[b]
                if (slots != null) for (k in plan.second) slots.add(k, k + 1)
                plansPatched++
            }
        }
        val lver = st.limitVersions(); val lm = syncedLimits
        for (b in 0 until buckets) if (lver[b] != lm[b]) { gpu.setLimits(b, st.limitList(b)); lm[b] = lver[b]; plansPatched++ }
    }

    /** Наборов (планов стадий и списков пределов), переписанных заливками по кускам, — для отчёта о цене. */
    var plansPatched = 0L; private set

    // Касания, широкая фаза, пластичность и сон прошлой заливки (их массивы заливка по кускам дополняет на месте).
    private var lastPairs: io.github.some_example_name.physics.ContactPairsExport? = null
    private var lastContacts: io.github.some_example_name.physics.ContactExport? = null
    private var lastPrepare: io.github.some_example_name.physics.ContactPrepareExport? = null
    private var lastPlastic: io.github.some_example_name.physics.PlasticExport? = null
    private var lastSleepWake: io.github.some_example_name.physics.SleepWakeExport? = null

    /**
     * Касания, широкая фаза, пластичность и сон — общий конец заливки целиком и по кускам. [t0] — время конца копии мира.
     * [mid] — заливка посреди тика ([midPatch]): направления обходов — карты на подшаге остановки, широкая фаза — на карте.
     */
    private fun finishUpload(st: BodyState, keep: Boolean, restore: Boolean, t0: Long, r: RefreshRanges? = null,
                             resync: Boolean = false, grow: ExportGrowth = ExportGrowth(), mid: Boolean = false) {
        var t = t0; var t2: Long
        if (!mid) backwards = st.sweepBackwards
        contacts = st.contactsOn && st.contacts != null
        if (contacts) {
            // Заливка по кускам: массивы касаний по частице и строки пар покоя и рёбер контура — те же, заново только задетые тела.
            val lc = lastContacts; val lp = lastPrepare
            val patch = r != null && lc != null && lp != null && st.contactsPatchable(lc, lp)
            // Новое тело: его записи пар покоя и рёбер контура дописаны за прежними — их хвост тоже отрезок.
            if (patch) st.contactRanges(r!!, restBefore = lp!!.restOther.size, bndBefore = lp.bndOther.size)
            // Широкая фаза по кускам (30.11): её данные держит карта (keep), а ткань (смежность, пары покоя, радиусы) — та же,
            // что в прошлой выгрузке, кроме задетых тел. Прежде выгрузка копировала по событию весь мир.
            val lpx = lastPairs
            val pairsPatch = patch && (keep || mid) && lpx != null && st.pairsPatchable(lpx)
            val px = if (pairsPatch) st.exportContactPairsPatch(lpx!!, r!!, grow) else st.exportContactPairs(keep || mid)
            lastPairs = px
            if (pairsPatch && PATCH_CHECK) pairsMismatch(px, st.exportContactPairs(true))
                ?.let { error("широкая фаза по кускам разошлась с выгрузкой целиком: $it") }
            t2 = System.nanoTime(); exportNs += t2 - t; exportParts[1] += t2 - t
            // Посреди тика признак упоров — по задетым частицам, без прохода по всем вершинам контура.
            if (!mid) gpu.limitFixedTo(px.verts)
            else gpu.noteFixedAmong(r!!.particles, st.invMass, st.contacts!!)
            gpu.broadphase.upload(px, resident = true, patch = if (pairsPatch) r else null, grownFrom = grow.map)
            // Заливка могла выделить слоты снимка заново, а отброшенный тик (у Kotlin) берёт широкую фазу оттуда: начало тика
            // — снова в снимок (кусок 30).
            if (keep && restore) gpu.broadphase.snapshot()
            t = System.nanoTime(); uploadNs[1] += t - t2
            val cx = if (patch) st.exportContactsPatch(lc!!, r!!, grow) else st.exportContacts(chain = true)
            val prepare = if (patch) st.exportContactPreparePatch(lp!!, r!!, resync, grow) else st.exportContactPrepare(chain = true)
            lastContacts = cx; lastPrepare = prepare
            if (patch && PATCH_CHECK && !mid) contactsMismatch(cx, prepare, st.exportContacts(chain = true), st.exportContactPrepare(chain = true))
                ?.let { error("касания по кускам разошлись с выгрузкой целиком: $it") }
            t2 = System.nanoTime(); exportNs += t2 - t; exportParts[2] += t2 - t
            gpu.contactUpload(cx, prepare, gpu.broadphase, if (patch) r else null, resync = patch && resync)
            if (!mid) gpu.chainStart()
            firstUpdate = true; firstFull = px.full; firstStatic = px.staticRebuild; alwaysFull = px.alwaysFull
            // Посреди тика контур сменился: пары — на следующем же подшаге, и чётном, и нечётном (prepareContactStage:
            // «сразу после любого изменения контура»).
            if (mid) forcePairs = true
            t = System.nanoTime(); uploadNs[2] += t - t2
        }
        // Пластичность и сон — так же по кускам (связи, треугольники и частицы задетых тел).
        val lpl = lastPlastic; val lsw = lastSleepWake
        val plasticPatch = r != null && lpl != null && st.plasticPatchable(lpl)
        val sleepPatch = r != null && lsw != null
        val plastic = if (plasticPatch) st.exportPlasticPatch(lpl!!, r!!, resync, grow) else st.exportPlastic()
        val sleepWake = if (sleepPatch) st.exportSleepWakePatch(lsw!!, r!!, grow) else st.exportSleepWake()
        if (PATCH_CHECK && !mid && (plasticPatch || sleepPatch)) {
            val qp = st.exportPlastic(); val qs = st.exportSleepWake()
            // Выдержки — состояние, которое ведёт карта (у чистых тел копия хоста — с прошлой заливки): их не сверять.
            val bad = (if (!qp.conGone.contentEquals(plastic.conGone)) "conGone" else null)
                ?: (if (!qp.triOff.contentEquals(plastic.triOff)) "triOff" else null)
                ?: (if (qs.on != sleepWake.on || !qs.bits.contentEquals(sleepWake.bits)) "биты сна" else null)
            if (bad != null) error("пластичность или сон по кускам разошлись с выгрузкой целиком: $bad")
        }
        lastPlastic = plastic; lastSleepWake = sleepWake
        t2 = System.nanoTime(); exportNs += t2 - t; exportParts[3] += t2 - t
        gpu.plasticUpload(plastic, if (plasticPatch) r else null, resync = plasticPatch && resync)
        gpu.sleepUpload(sleepWake, if (sleepPatch) r else null)
        // События варианта Б: после пластичности (у EventWorld её отметки «выбыло»).
        gpu.writeEvents()
        uploadNs[3] += System.nanoTime() - t2
        for (g in graphs.values) g.checked = false
    }

    /**
     * Планы шагов прошлых выгрузок по наборам (кусок 28): следующая выгрузка пересобирает их только у наборов, чья версия
     * сменилась (событие задевает один-два набора из сотен).
     */
    val exportCache = io.github.some_example_name.physics.SubstepExportCache()

    /**
     * Цена заливок по частям (нс за все заливки, только для отчёта): выгрузка у Kotlin и копия на карту — мир (частицы и
     * стадии), широкая фаза, касания, пластичность и сон.
     */
    val exportParts = LongArray(4)
    val uploadNs = LongArray(4)

    /** Сколько раз граф тика после заливки прошёл сверку сухим прогоном и пошёл в дело без записи (для отчёта о цене). */
    var graphsKept = 0L; private set

    /** Время выгрузок мира у Kotlin во всех заливках (нс, для отчёта о цене заливки: остальное — копирование на карту). */
    var exportNs = 0L; private set

    /**
     * Тик на карте: [input] и [joints] — входы тика с процессора (после stepInputs), [fastAllowed] — быстрый проход
     * скоростей допущен (velocityFastAllowed: без мыши, хватки и гравитации — на весь тик).
     */
    fun tick(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean) {
        tickStart()
        beginTick(input, joints)
        body(fastAllowed)
        ticksSinceStart++
    }

    // --- вариант Б: карта стоит после подшага с событием (haltAt в substep.cu, решение автора 29.11) ---

    private var tickStartBackwards = false
    private var tickStartChain = false
    /** Заливка посреди тика сменила контур: следующий подшаг обновляет пары, какой бы он ни был ([pairs]). */
    private var forcePairs = false

    /**
     * Начало тика: остановки и событий нет; направления обходов — на начало тика (граф тика хост не проходит, по ним —
     * направления после подшага остановки, [haltedAfter]).
     */
    private fun tickStart() {
        gpu.clearHalt()
        if (gpu.eventsOn) { gpu.clearEvents(); gpu.clearWakes() }
        tickStartBackwards = backwards; tickStartChain = gpu.chainDirection
    }

    /**
     * Остановка тика картой (событие варианта Б или флаги): слово haltAt — номер подшага + 1 и признак HALT_WAKE (встала
     * сразу после сборки касаний подшага: удар по спящему, кусок 3); 0 — тик досчитан. Остановка снимается сразу. Номер
     * подшага — [haltStep], признак — [haltWake].
     */
    fun takeHalt(): Int {
        val at = gpu.haltedAt()
        if (at == 0) return 0
        gpu.clearHalt()
        // Подшаги за остановкой карта прошла холостыми. Их хостовая часть — направления обходов (их ставят haltedAfter*) и
        // очистка списков плавности на последнем подшаге: её — назад.
        if (haltStep(at) < SUBSTEPS - 1) gpu.undoLastLerps()
        return at
    }

    /**
     * Хост — как сразу после сборки касаний подшага [step] (вариант Б, кусок 3): обход связей подшага прошёл, решения касаний
     * ещё не было — направление обхода касаний после step подшагов.
     */
    fun haltedAfterPrepare(step: Int) {
        backwards = tickStartBackwards xor ((step + 1) % 2 == 1)
        gpu.chainDirection = tickStartChain xor (step % 2 == 1 && contacts && gpu.chainFlips)
        if (contacts) firstUpdate = false
    }

    /**
     * Хост — как после подшага [step] (граф тика хост не проходит, а запуски по одному прошли его весь): обход связей и
     * касаний меняет направление каждый подшаг, первое обновление пар тика уже было (подшаг 0).
     */
    fun haltedAfter(step: Int) {
        val odd = (step + 1) % 2 == 1
        backwards = tickStartBackwards xor odd
        gpu.chainDirection = tickStartChain xor (odd && contacts && gpu.chainFlips)
        if (contacts) firstUpdate = false
    }

    /**
     * Тик дальше остановки (вариант Б, после [midPatch]): подшаги [from] until SUBSTEPS запусками по одному — у каждого в
     * конце своя проверка остановки (err_at), — затем конец тика (пластичность). Ждёт конца на карте. Запуски по одному, а
     * не граф: после заливки посреди тика сетки ядер другие (вершин контура, пар), а сверка графа сухим прогоном — хост без
     * карты; запуски же идут, пока карта считает прежние (у миллиона частиц подшаг на карте ~2.7 мс, запуски подшага ~0.6).
     */
    fun resume(from: Int, fastAllowed: Boolean, fromPairs: Boolean = false) {
        val cu = gpu.driver
        if (stepEvents[0] == 0L) { stepEvents[0] = cu.event(); stepEvents[1] = cu.event() }
        for (step in from until SUBSTEPS) {
            // После пробуждения ударом ([fromPairs], кусок 3): подшаг [from] — с пар и подготовки касаний заново (обход связей
            // его уже прошёл), без второй проверки удара — как второй prepare у Kotlin.
            val again = fromPairs && step == from
            if (!again) blocks(step)
            pairs(step); prepare(step, wakeCheck = !again); solve(); velocities(step, fastAllowed); cancel(step)
            gpu.markErrAt(step)
            // Карта считает этот подшаг, хост смотрит, не встала ли она на прошлом: запуски дальше остановки пусты (~0.6 мс
            // хоста на подшаг, у миллиона ~9 остановок на тик), а запас в один подшаг держит карту занятой.
            cu.record(stepEvents[step and 1])
            if (step > from && !resumeAll) {
                cu.waitEvent(stepEvents[(step - 1) and 1])
                if (gpu.peekHalt() != 0) { cu.streamSync(0L); return }
            }
        }
        endTick()
        cu.streamSync(0L)
    }

    /** События конца подшага досчёта ([resume]): по два, через раз. */
    private val stepEvents = LongArray(2)

    /**
     * Досчёт без подглядывания: [resume] ставит все подшаги до конца тика (только сверки, CudaTickDevice.resumeAll). Сколько
     * подшагов хост успел поставить за остановкой, у обычного досчёта зависит от времени; итог от этого зависеть не должен.
     */
    var resumeAll = false

    /** Тик без входов: всё, что после заливки входов тика (это и записывает граф). */
    private fun body(fastAllowed: Boolean) {
        // Широкая фаза на начало тика — в снимок (кусок 29): отброшенный тик Kotlin считает от неё, а не с полной перестройкой.
        if (contacts) gpu.broadphase.snapshot()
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
        tickStart()
        beginTick(input, joints)
        for (step in 0 until steps) {
            blocks(step); pairs(step); prepare(step); solve(); velocities(step, fastAllowed); cancel(step)
        }
        gpu.driver.streamSync(0L)
    }

    // --- тик графом CUDA ---

    /** Тиков с последней заливки ([start]): 0 — следующий тик первый после неё (свой граф: первая перестройка пар). */
    var ticksSinceStart = 0; private set
    /** Сколько раз граф тика записывался заново (для отчёта о цене). */
    var captures = 0L; private set
    /** Сверок графа после заливки, в которых пришлось поправить узлы, и сколько узлов поправлено всего (для отчёта о цене). */
    var graphsUpdated = 0L; private set
    var nodesUpdated = 0L; private set
    /** Сверок, после которых граф негоден (другие ядра или другое их число) и записывается заново (для отчёта о цене). */
    var graphsStale = 0L; private set
    private var gStream = 0L

    /** Граф тика одного вида: записанный граф, готовый к запуску, его запуски по порядку; сверен ли с последней заливки. */
    private class TickGraph(val graph: Long, val exec: Long, val trace: CudaDriver.LaunchTrace) { var checked = true }

    /** Графы тика по виду: ключ — первый ли тик после заливки (и как в нём перестраивается широкая фаза), липучки, быстрый проход. */
    private val graphs = HashMap<String, TickGraph>()

    /**
     * Тот же тик, что [tick], но его запуски записаны графом CUDA один раз и дальше проигрываются целиком: у каждого
     * запуска на Windows своя цена, а их ~150 на подшаг (замер 28.11: 100 тыс. частиц — 50 мс на тик запусками по одному).
     * Графов — по виду тика: первый тик после заливки (его первая перестройка пар — как решил Kotlin: полная или нет, с
     * неподвижной сеткой или без; признак полной ставит запуск в графе) и обычный; число липучек и быстрый проход — тоже в
     * ключе. Входы тика заливаются до графа, после графа — ожидание его конца (раз в тик: следующие входы перепишут то, что
     * он читает).
     *
     * Граф переживает заливку мира (кусок 25). Запись берёт у запуска только ядро, сетку, блок и значения аргументов, а память
     * карты (массивы мира, структуры в памяти констант) ядра читают уже при проигрывании. Поэтому после заливки граф годен,
     * если тик запустил бы те же ядра в том же порядке, — это и проверяет сверка ([checkGraph]): тик сухим прогоном, без
     * карты, запуск за запуском против записанных. Сетки и аргументы, сменившиеся с заливкой (вершин контура, пар среды,
     * связей, блоков стало больше или меньше), правятся прямо в готовом графе по узлу; другие ядра или другое их число —
     * граф записывается заново. Запись с instantiate стоила ~23 мс на тик мира игры, сверка — запуски с хоста без карты
     * (замер 28.11, docs/CUDA_PORT.md).
     */
    fun tickGraph(input: TickInputExport, joints: JointsExport, fastAllowed: Boolean) {
        val cu = gpu.driver
        val tPrep = System.nanoTime() // время — только для отчёта (graphPrepNs)
        tickStart()
        gpu.tickInput(input); gpu.joints(joints)
        // Ждать — только поток по умолчанию (там вход тика), а не весь контекст: у других миров карты (этап 4, CudaWorlds) в
        // том же контексте идут свои графы, и ожидание контекста ставило бы миры в очередь.
        cu.streamSync(0L)
        val first = ticksSinceStart == 0 && contacts
        val key = (if (first) "F|$firstFull|$firstStatic|" else "R|") + "${joints.a.size}|$fastAllowed"
        var g = graphs[key]
        if (g != null && !g.checked) {
            if (checkGraph(g, fastAllowed)) {
                g.checked = true
                val fixed = cu.checkUpdated
                if (fixed == 0) graphsKept++ else { graphsUpdated++; nodesUpdated += fixed }
            } else { cu.graphExecDestroy(g.exec); cu.graphDestroy(g.graph); graphs.remove(key); g = null; graphsStale++ }
        }
        if (g == null) {
            if (gStream == 0L) gStream = cu.streamCreate()
            gpu.lerpsFixed = true
            cu.stream = gStream
            val trace = CudaDriver.LaunchTrace()
            cu.trace = trace
            cu.beginCapture(gStream)
            var graph = 0L
            try { body(fastAllowed) } finally {
                graph = cu.endCapture(gStream); cu.stream = 0L; gpu.lerpsFixed = false; cu.trace = null
            }
            trace.nodes = cu.graphChain(graph, trace.n)
            g = TickGraph(graph, cu.graphInstantiate(graph), trace)
            graphs[key] = g
            captures++
        } else if (first) firstUpdate = false // без записи хост не прошёл первую перестройку пар — отметить, что она была
        graphPrepNs += System.nanoTime() - tPrep
        cu.graphLaunch(g.exec, gStream)
        cu.streamSync(gStream)
        ticksSinceStart++
    }

    /**
     * Время подготовки тика графом с начала (нс, только для отчёта): вход тика, сверка графа сухим прогоном с правкой узлов,
     * запись заново — всё до запуска графа.
     */
    var graphPrepNs = 0L; private set

    /**
     * Сверка графа [g] сухим прогоном (CudaDriver.beginCheck): [body] — те же решения хоста и те же запуски, что при записи,
     * но на карту ничего не идёт, а узлы со сменившимися сеткой или аргументами правятся в готовом графе. То, что body
     * меняет на хосте как тик (направления обхода блоков и касаний, первая перестройка пар), возвращается как было: дальше
     * тик либо проиграет сверенный граф, либо запишет новый с того же состояния. false — граф негоден.
     */
    private fun checkGraph(g: TickGraph, fastAllowed: Boolean): Boolean {
        val cu = gpu.driver
        val keepBackwards = backwards; val keepFirst = firstUpdate; val keepChain = gpu.chainDirection
        gpu.lerpsFixed = true
        cu.beginCheck(g.trace, g.exec)
        var ok = false
        try { body(fastAllowed) } finally { ok = cu.endCheck(); gpu.lerpsFixed = false }
        backwards = keepBackwards; firstUpdate = keepFirst; gpu.chainDirection = keepChain
        return ok
    }

    /** Время [ticks] тиков графом по событиям карты на потоке графа (вместе с заливкой входов), мс на тик. */
    fun timedGraph(ticks: Int, input: TickInputExport, joints: JointsExport, fastAllowed: Boolean): Double {
        val cu = gpu.driver
        tickGraph(input, joints, fastAllowed) // граф записан
        tickGraph(input, joints, fastAllowed) // и обычный (после первого тика после заливки)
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

    private fun dropGraphs() {
        val cu = gpu.driver
        for (g in graphs.values) { cu.graphExecDestroy(g.exec); cu.graphDestroy(g.graph) }
        graphs.clear()
    }

    /** Освободить поток, графы и события досчёта. */
    fun close() {
        dropGraphs(); gpu.driver.streamDestroy(gStream); gStream = 0L
        for (k in stepEvents.indices) if (stepEvents[k] != 0L) { gpu.driver.destroyEvent(stepEvents[k]); stepEvents[k] = 0L }
    }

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

    /**
     * Подшаг: список пар — на чётных подшагах (без событий контур тот же) и сразу после заливки посреди тика (вариант Б:
     * контур сменился, [forcePairs]); первая перестройка — как решил Kotlin.
     */
    fun pairs(step: Int) {
        updateNow = false
        if (!contacts) return
        updateNow = step % 2 == 0 || forcePairs
        forcePairs = false
        val full = if (firstUpdate) firstFull else alwaysFull
        val static = firstUpdate && firstStatic
        if (updateNow) firstUpdate = false
        gpu.chainPairs(updateNow, full, static)
    }

    /** Подшаг: CCD, пробой, сборка касаний, удар по спящему ([wakeCheck]), учёт импульса. */
    fun prepare(step: Int, wakeCheck: Boolean = true) { if (contacts) gpu.chainPrepare(updateNow, step, wakeCheck) }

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
        tickStart()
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
        /** Признак остановки «сразу после сборки касаний подшага» в слове haltAt (HALT_WAKE в tick.cuh). */
        const val HALT_WAKE = 0x10000

        /** Подшаг остановки по слову [takeHalt] (−1 — не стоит). */
        fun haltStep(raw: Int): Int = if (raw == 0) -1 else (raw and 0xFFFF) - 1

        /** Встала ли карта сразу после сборки касаний (удар по спящему, кусок 3), а не в конце подшага. */
        fun haltWake(raw: Int): Boolean = (raw and HALT_WAKE) != 0

        /** Сверка каждой заливки по кускам с выгрузкой целиком (-Dcuda.patchCheck=1): только сверки, у игры выключена. */
        private val PATCH_CHECK = System.getProperty("cuda.patchCheck") == "1"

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
