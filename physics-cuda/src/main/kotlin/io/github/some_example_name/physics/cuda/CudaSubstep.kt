package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.ContactPrepareExport
import io.github.some_example_name.physics.ContactExport
import io.github.some_example_name.physics.IndexRuns
import io.github.some_example_name.physics.JointsExport
import io.github.some_example_name.physics.PLAN_AREAS
import io.github.some_example_name.physics.PLAN_BENDS
import io.github.some_example_name.physics.PLAN_EDGES
import io.github.some_example_name.physics.PLAN_FLAPS
import io.github.some_example_name.physics.PLAN_LINKS
import io.github.some_example_name.physics.PLAN_ORIENT
import io.github.some_example_name.physics.PLAN_STAGES
import io.github.some_example_name.physics.PLAN_VISC
import io.github.some_example_name.physics.PlasticExport
import io.github.some_example_name.physics.RefreshRanges
import io.github.some_example_name.physics.SUBSTEPS
import io.github.some_example_name.physics.SleepWakeExport
import io.github.some_example_name.physics.StageSteps
import io.github.some_example_name.physics.SubstepExport
import io.github.some_example_name.physics.TickInputExport
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ОБХОД БЛОКОВ ПОДШАГА НА КАРТЕ (этап 2, docs/CUDA_PORT.md): ядра substep.cu над копией выгрузки (SubstepExport).
 *
 * Мир лежит на карте; адреса его массивов и константы — одна структура DeviceWorld в памяти констант модуля
 * ([writeWorld], после каждой заливки). Ядра берут всё оттуда, у запуска — только направление обхода и признаки.
 * - [stage] — одна стадия по всем блокам или по всем наборам швов (для сверки по стадиям);
 * - [iteration] — обход целиком: блоки (интегрирование и все стадии одним запуском), швы, общий предел длины, липучки
 *   ([joints], кусок 6) и общий предел после них;
 * - [velocityBegin], [viscosity], [velocityEnd] — скорости подшага без касаний (кусок 2а);
 * - [tickBegin], [normalDrag] — сопротивление среды раз в тик (кусок 2б): положения начала тика и последний подшаг;
 * - [momentumBegin], [momentumCancel] — учёт импульса за тик (кусок 3): начало тика и конец последнего подшага;
 *   [momentumNote] — касания подшага в нём (кусок 5д): слияние групп и удержание;
 * - [contactUpload], [contactCcd], [contactPierce], [contactBuild], [contactSolve] — касания подшага: заливка, CCD (кусок
 *   5ж), поиск пробоя (5з), сборка списка (5е), позиционный проход.
 */
class CudaSubstep(private val cu: CudaDriver, ptx: String) : AutoCloseable {
    private val module = cu.loadPtx(ptx)
    /** Широкая фаза касаний (кусок 5и): своя структура PairWorld в том же модуле. */
    val broadphase = CudaBroadphase(cu, module)
    private val stageKernel = cu.function(module, "bucket_stage")
    private val blockKernel = cu.function(module, "block_pass")
    private val seamKernel = cu.function(module, "seam_pass")
    private val probeKernel = cu.function(module, "world_probe")
    private val velBeginKernel = cu.function(module, "velocity_begin")
    private val velEndKernel = cu.function(module, "velocity_end")
    private val viscKernel = cu.function(module, "viscosity_pass")
    private val dragParticleKernel = cu.function(module, "drag_particle")
    private val dragPairsKernel = cu.function(module, "drag_pairs")
    private val dragFlowKernel = cu.function(module, "drag_flow")
    private val dragBlocksKernel = cu.function(module, "drag_edges_blocks")
    private val dragSeamsKernel = cu.function(module, "drag_edges_seams")
    private val momFirstKernel = cu.function(module, "momentum_first")
    private val momBeginKernel = cu.function(module, "momentum_begin")
    private val momNoteKernel = cu.function(module, "momentum_note")
    private val momChunksKernel = cu.function(module, "momentum_chunks")
    private val momMergeKernel = cu.function(module, "momentum_merge")
    private val momApplyKernel = cu.function(module, "momentum_apply")
    private val orientBlocksKernel = cu.function(module, "orient_blocks")
    private val orientSeamsKernel = cu.function(module, "orient_seams")
    private val ctClearKernel = cu.function(module, "ct_clear")
    private val ctBonesKernel = cu.function(module, "ct_bones")
    private val ctBtClearKernel = cu.function(module, "ct_bt_clear")
    private val ctBtCountKernel = cu.function(module, "ct_bt_count")
    private val ctStartDeepKernel = cu.function(module, "ct_start_deep")
    private val ctSolveKernel = cu.function(module, "ct_solve")
    private val ctCountKernel = cu.function(module, "ct_count")
    private val ctScanKernel = cu.function(module, "ct_scan")
    private val ctFillKernel = cu.function(module, "ct_fill")
    private val ctAccumulateKernel = cu.function(module, "ct_accumulate")
    private val ctCapKernel = cu.function(module, "ct_cap")
    private val ctApplyKernel = cu.function(module, "ct_apply")
    private val ctRigidKernel = cu.function(module, "ct_rigid")
    private val fxListKernel = cu.function(module, "fx_list")
    private val fxSweepClearKernel = cu.function(module, "fx_sweep_clear")
    private val fxZKernel = cu.function(module, "fx_z")
    private val fxSolveKernel = cu.function(module, "fx_solve")
    private val fxRestitutionKernel = cu.function(module, "fx_restitution")
    private val scanTilesKernel = cu.function(module, "scan_tiles")
    private val scanPartialsKernel = cu.function(module, "scan_partials")
    private val scanApplyKernel = cu.function(module, "scan_apply")
    private val jointSolveKernel = cu.function(module, "joint_solve")
    private val jointNoteKernel = cu.function(module, "joint_note")
    private val jointProbeKernel = cu.function(module, "joint_probe")
    private val ccdResetKernel = cu.function(module, "ccd_reset")
    private val ccdPairsKernel = cu.function(module, "ccd_pairs")
    private val ccdFlagsKernel = cu.function(module, "ccd_flags")
    private val ccdWriteKernel = cu.function(module, "ccd_write")
    private val gscanTilesKernel = cu.function(module, "gscan_tiles")
    private val gscanPartialsKernel = cu.function(module, "gscan_partials")
    private val gscanApplyKernel = cu.function(module, "gscan_apply")
    private var dCcdFlag = 0L; private var dCcdStart = 0L; private var dCcdScanPart = 0L
    private var ccdVerts = 0; private var ccdTiles = 1

    /**
     * Задетые CCD вершины контура в его порядке (hitList) и их число (ccdState[2]): признаки, многоблочный скан, запись по
     * местам. Без удара признаки нулевые, и список пуст, как у прежнего ядра одним блоком.
     */
    private fun ccdList() {
        if (ccdVerts == 0) return
        val blocks = minOf((ccdVerts + PARTICLE_THREADS - 1) / PARTICLE_THREADS, GRID_CAP)
        MemoryStack.stackPush().use { stack -> cu.launch(ccdFlagsKernel, blocks, PARTICLE_THREADS, 0, KernelArgs(stack, 1).ptr(dCcdFlag).done()) }
        MemoryStack.stackPush().use { stack ->
            cu.launch(gscanTilesKernel, ccdTiles, 1024, 0, KernelArgs(stack, 4).ptr(dCcdFlag).ptr(0L).int(ccdVerts).ptr(dCcdScanPart).done())
        }
        MemoryStack.stackPush().use { stack ->
            cu.launch(gscanPartialsKernel, 1, 1024, 0, KernelArgs(stack, 4).ptr(dCcdScanPart).ptr(0L).int(ccdVerts).ptr(dCcdState + 8L).done())
        }
        MemoryStack.stackPush().use { stack ->
            cu.launch(gscanApplyKernel, ccdTiles, 1024, 0, KernelArgs(stack, 5).ptr(dCcdFlag).ptr(dCcdStart).ptr(0L).int(ccdVerts).ptr(dCcdScanPart).done())
        }
        MemoryStack.stackPush().use { stack ->
            cu.launch(ccdWriteKernel, blocks, PARTICLE_THREADS, 0, KernelArgs(stack, 2).ptr(dCcdFlag).ptr(dCcdStart).done())
        }
    }

    private val ccdBonesFirstKernel = cu.function(module, "ccd_bones_first")
    private val ccdBonesUniteKernel = cu.function(module, "ccd_bones_unite")
    private val ccdRootsKernel = cu.function(module, "ccd_roots")
    private val ccdIslandsKernel = cu.function(module, "ccd_islands")

    /**
     * Обрезка CCD после списка задетых (finishCcd, кусок 18): кости — первая задетая клетка и время, острова костей, корни
     * островов, затем варп на остров (суммы острова в порядке Kotlin). Без удара ядра сразу выходят. Прежде — одна нить
     * на все задетые (ccd_finish): на миллионе частиц удары каждый подшаг, ~1 мс на подшаг.
     */
    private fun ccdFinish() {
        if (ccdVerts == 0) return
        runEach(ccdBonesFirstKernel, ccdVerts)
        runEach(ccdBonesUniteKernel, ccdVerts)
        runEach(ccdRootsKernel, ccdVerts)
        boneWarps(ccdIslandsKernel, ccdVerts)
    }
    private val pcBoundsKernel = cu.function(module, "pc_bounds")
    private val pcCountKernel = cu.function(module, "pc_count")
    private val pcScanKernel = cu.function(module, "pc_scan")
    private val pcWriteKernel = cu.function(module, "pc_write")
    private val pcListKernel = cu.function(module, "pc_list")
    private val cbFlagsKernel = cu.function(module, "cb_flags")
    private val cbScanKernel = cu.function(module, "cb_scan")
    private val cbWriteKernel = cu.function(module, "cb_write")
    private val rsTouchedKernel = cu.function(module, "rs_touched")
    private val rsTouchedBonesKernel = cu.function(module, "rs_touched_bones")
    private val rsSolveKernel = cu.function(module, "rs_solve")
    private val rsBonesKernel = cu.function(module, "rs_bones")
    private val fdlibmProbeKernel = cu.function(module, "fdlibm_probe")
    private val contactProbeKernel = cu.function(module, "contact_probe")
    private val tickInputKernel = cu.function(module, "tick_input")
    private val lerpsKernel = cu.function(module, "substep_lerps")
    private val tickProbeKernel = cu.function(module, "tick_probe")
    private val worldAddress: Long
    private val worldBytes: Long
    private val tickAddress: Long
    private val tickBytes: Long
    private val contactAddress: Long
    private val contactBytes: Long
    private val jointAddress: Long
    private val jointBytes: Long
    private val eventsAddress: Long
    private val eventsBytes: Long
    private val eventsProbeKernel = cu.function(module, "events_probe")
    init {
        val (a, b) = cu.global(module, "W"); worldAddress = a; worldBytes = b
        val (c, d) = cu.global(module, "T"); tickAddress = c; tickBytes = d
        val (f, g) = cu.global(module, "C"); contactAddress = f; contactBytes = g
        val (j, k) = cu.global(module, "J"); jointAddress = j; jointBytes = k
        val (ea, eb) = cu.global(module, "EV"); eventsAddress = ea; eventsBytes = eb
        // Виды касаний в contact.cuh записаны числами: сверка с законом.
        check(SubstepExport.CONTACT_KIND_SOFT.toInt() == 0 && SubstepExport.CONTACT_KIND_FIXED.toInt() == 1 &&
            SubstepExport.CONTACT_KIND_PUSHED.toInt() == 2 && SubstepExport.CONTACT_KIND_OWN.toInt() == 3 &&
            SubstepExport.CONTACT_KIND_OWN_PUSHED.toInt() == 4) { "виды касаний разошлись с KIND_* в contact.cuh" }
        // Упоры в неподвижное: число проходов и жёсткость записаны в substep.cu числами (FIXED_SWEEPS, FIXED_OMEGA).
        check(SubstepExport.CONTACT_FIXED_SWEEPS == FIXED_SWEEPS && SubstepExport.CONTACT_FIXED_OMEGA == 8.0f) {
            "упоры разошлись с FIXED_SWEEPS и FIXED_OMEGA в substep.cu"
        }
    }
    val registers: Int = cu.functionAttribute(blockKernel, CudaDriver.CU_FUNC_ATTRIBUTE_NUM_REGS)
    /** Общая память ядра блоков на блок CUDA, байт (частицы блока и рабочая память стадий). */
    val blockShared: Int = cu.functionAttribute(blockKernel, CudaDriver.CU_FUNC_ATTRIBUTE_SHARED_SIZE_BYTES)

    /** Сколько блоков ядра блоков по [threads] нитей помещается на SM разом: на большом мире обход блоков упирается в это. */
    fun blockKernelsPerSm(threads: Int): Int = cu.blocksPerSm(blockKernel, threads)

    /**
     * Память карты под заливки (кусок 17): мир, касания, пластичность, сон — свой пул у каждой (порядок массивов свой); на
     * карту всё идёт одним копированием на заливку (кусок 26, UploadStage).
     */
    private val uploadStage = UploadStage(cu, cu.function(module, "scatter_segments"))
    private val worldPool = UploadPool(cu, uploadStage)
    private val contactPool = UploadPool(cu, uploadStage)
    private val plasticPool = UploadPool(cu, uploadStage)
    private val sleepPool = UploadPool(cu, uploadStage)
    private val edgePool = UploadPool(cu, uploadStage)

    // --- вариант Б событий посреди тика (решение автора 29.11; block.cuh edgeEvent, docs/CUDA_PORT.md) ---

    /**
     * События посреди тика по варианту Б: разрыв и раздавливание в проходе пределов длины карта делает сразу (гасит связи и
     * треугольники ребра), а список событий подшага забирает хост — остальное делает Kotlin (DeviceTick.applyDeviceTears).
     * false — по-старому: событие останавливает набор (флаг 4), тик у Kotlin. Ставит устройство тика до заливки.
     */
    var eventsOn = false
    private var dEvents = 0L; private var dEventCount = 0L; private var eventCap = 0
    private var dConEdge = 0L; private var dConOfEdge = 0L; private var dConNext = 0L
    private var dEdgeTriStart = 0L; private var dEdgeTris = 0L
    private var eventsProbed = false

    /**
     * Рёбра для гибели на карте (вариант Б): ребро связи, связи ребра цепочкой, треугольники ребра. Меняются только с новым
     * телом и упаковкой списков (у упаковки другое число связей — заливка целиком): по кускам — отрезки связей [links], у
     * массивов по ребру — тот же объект (ничего) или сверкой (новое тело: хвост).
     */
    fun uploadEdges(conEdge: IntArray, conOfEdge: IntArray, conNext: IntArray, triStart: IntArray, tris: IntArray,
                    links: IndexRuns?) {
        edgePool.begin()
        dConEdge = edgePool.constIntsRuns(conEdge, links); dConNext = edgePool.constIntsRuns(conNext, links)
        val none = if (links != null) IndexRuns() else null
        // Голова цепочки связей ребра меняется по месту и вне отрезков связей (рождение связи, упаковка по месту ставит −1
        // погибшему ребру) — всегда сверкой (у миллиона частиц ~12 МБ сравнения). Треугольники рёбер — запечённая топология:
        // тот же объект или новое тело (другой объект — сверкой).
        dConOfEdge = edgePool.constIntsRuns(conOfEdge, null)
        dEdgeTriStart = edgePool.constIntsRuns(triStart, none); dEdgeTris = edgePool.constIntsRuns(tris, none)
        edgePool.flush()
        // Список событий подшага: место — по числу связей с запасом (больше — флаг ERR_EVENT_ROOM, тик у Kotlin). Пробуждения
        // (кусок 3) — пары «касание, спящая клетка», места столько же.
        val cap = maxOf(4096, e.conA.size / 32)
        if (cap > eventCap) {
            cu.free(dEvents); if (dEventCount == 0L) dEventCount = cu.alloc(4L)
            dEvents = cu.alloc(4L * cap); eventCap = cap
            cu.free(dWakes); if (dWakeCount == 0L) dWakeCount = cu.alloc(4L)
            dWakes = cu.alloc(8L * cap)
        }
        clearEvents(); clearWakes()
    }

    private var dWakes = 0L; private var dWakeCount = 0L

    /**
     * Пробуждения подшага (вариант Б, кусок 3): спящие клетки в порядке касаний, которые их будят (как обходит их
     * noteSleepContacts: с повторами); больше места — null.
     */
    fun readWakes(): IntArray? {
        if (dWakeCount == 0L) return IntArray(0)
        val c = IntArray(1); cu.readInts(dWakeCount, c)
        if (c[0] > eventCap) return null
        if (c[0] == 0) return IntArray(0)
        val pairs = IntArray(2 * c[0]); cu.readInts(dWakes, pairs, pairs.size)
        val order = (0 until c[0]).sortedBy { pairs[2 * it] }
        return IntArray(c[0]) { pairs[2 * order[it] + 1] }
    }

    /** Список пробуждений — снова пуст. */
    fun clearWakes() { if (dWakeCount != 0L) cu.writeInts(dWakeCount, intArrayOf(0)) }

    /** EventWorld на карту (после заливки пластичности: у неё отметки «выбыло» для гибели на месте). */
    fun writeEvents() {
        val on = eventsOn && dConEdge != 0L && dEvents != 0L
        val ptrs = longArrayOf(dEvents, dEventCount, dConEdge, dConOfEdge, dConNext, dEdgeTriStart, dEdgeTris, dConGone, dWakes, dWakeCount)
        val ints = intArrayOf(if (on) 1 else 0, eventCap, eventCap)
        val size = (8L * ptrs.size + 4L * ints.size + 7) / 8 * 8
        check(size == eventsBytes) { "EventWorld: на карте $eventsBytes байт, а у хоста $size — поля разошлись с substep.cu" }
        val buf = MemoryUtil.memCalloc(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        try {
            for (p in ptrs) buf.putLong(p)
            for (v in ints) buf.putInt(v)
            buf.flip()
            cu.upload(eventsAddress, buf, size)
        } finally { MemoryUtil.memFree(buf) }
        if (!eventsProbed) {
            val out = cu.alloc(8L)
            try {
                MemoryStack.stackPush().use { stack -> cu.launch(eventsProbeKernel, 1, 1, 0, KernelArgs(stack, 1).ptr(out).done()) }
                val got = IntArray(2); cu.readInts(out, got)
                check(got[0] == 8 * ptrs.size && got[1].toLong() == eventsBytes) {
                    "EventWorld: на карте поле on с ${got[0]}, размер ${got[1]}; у хоста ${8 * ptrs.size} и $size"
                }
            } finally { cu.free(out) }
            eventsProbed = true
        }
    }

    /** События подшага (вариант Б): (связь shl 3) or вид, как записала карта (порядок — атомиков); больше места — null. */
    fun readEvents(): IntArray? {
        if (dEventCount == 0L) return IntArray(0)
        val c = IntArray(1); cu.readInts(dEventCount, c)
        val count = c[0]
        if (count > eventCap) return null
        val out = IntArray(count)
        if (count > 0) cu.readInts(dEvents, out, count)
        return out
    }

    /** Список событий — снова пуст (перед подшагом). */
    fun clearEvents() { if (dEventCount != 0L) cu.writeInts(dEventCount, intArrayOf(0)) }

    /** Остановка тика после подшага (haltAt в substep.cu): ядра тика выходят сразу, пока он стоит. */
    private val haltAddress: Long = cu.global(module, "haltAt").first

    /** Остановки нет: тик на карте снова идёт (перед каждым тиком и после того, как хост забрал остановку). */
    fun clearHalt() = cu.memsetD32(haltAddress, 0, 1)

    /** После какого подшага карта стоит (номер + 1; 0 — не стоит). Читать после конца тика на карте. */
    fun haltedAt(): Int { val a = IntArray(1); cu.readInts(haltAddress, a); return a[0] }

    private var peekStream = 0L
    private var peekHost: java.nio.ByteBuffer? = null

    /**
     * То же, что [haltedAt], но не дожидаясь работы, уже поставленной в поток по умолчанию (досчёт тика, CudaTick.resume:
     * карта считает подшаг k, а хост смотрит, не встала ли она на k − 1, — запускать подшаги дальше остановки незачем).
     */
    fun peekHalt(): Int {
        if (peekStream == 0L) { peekStream = cu.streamCreate(); peekHost = cu.allocHost(16) }
        val buf = peekHost!!
        cu.peek(MemoryUtil.memAddress(buf), haltAddress, 4L, peekStream)
        return buf.order(ByteOrder.LITTLE_ENDIAN).getInt(0)
    }

    /** Направление обхода касаний меняется каждый подшаг (CT_SWEEP_FLIP): вариант Б восстанавливает его после остановки. */
    val chainFlips: Boolean get() = ce?.sweepFlip == true && cb != null

    /**
     * Заливка посреди тика (вариант Б, CudaTick.midPatch): массивы, которые ведёт карта, и её рабочая память остаются
     * (UploadPool.midTick), липучки и вход тика — тоже. Ставит CudaTick на время заливки.
     */
    var midTick = false

    /** Слотов, которые заливка посреди тика не смогла удержать (UploadPool.midMissed), — тогда тик дальше не карты. */
    val midMissed: Int get() = worldPool.midMissed + contactPool.midMissed + plasticPool.midMissed

    /**
     * Карта погасила связи и треугольники событий (вариант Б), а Kotlin их не принял (тик отдан ему, список событий не
     * влез): копии хоста этих массивов на карте больше не верны — следующая заливка зальёт их целиком.
     */
    fun forgetEventKills() {
        worldPool.forget(dConDeadSlot); worldPool.forget(dTriAliveSlot); plasticPool.forget(dConGone)
    }

    private var dConDeadSlot = 0L; private var dTriAliveSlot = 0L

    /** Байт заливок: залито копией и сверено без заливки (были те же) — для отчёта о цене (кусок 26). */
    val uploadBytes: LongArray get() = longArrayOf(
        worldPool.copied + contactPool.copied + plasticPool.copied + sleepPool.copied + broadphase.stagedBytes,
        worldPool.skipped + contactPool.skipped + plasticPool.skipped + sleepPool.skipped + broadphase.skippedBytes)

    lateinit var e: SubstepExport
        private set
    /** Нитей на блок CUDA: по самому широкому шагу стадий, как у связей (CudaLinkPass.autoThreads). -Dcuda.threads — руками. */
    var threads = 32
        private set

    // Адреса массивов на карте — то, что нужно читать обратно.
    private var dPx = 0L; private var dPy = 0L; private var dPrevX = 0L; private var dPrevY = 0L; private var dVy = 0L
    private var dInContact = 0L; private var dBlocked = 0L; private var dBoneHit = 0L
    private var dNearItems = 0L; private var dNearCount = 0L; private var dErr = 0L; private var dEventAt = 0L; private var dCapHits = 0L
    private var dVx = 0L; private var dBeforeX = 0L; private var dBeforeY = 0L
    private var dTargetX = 0L; private var dTargetY = 0L; private var dTargetL = 0L; private var dSpeedCaps = 0L; private var dPeak = 0L
    private var dJitterX = 0L; private var dJitterY = 0L; private var dAnchorX = 0L; private var dAnchorY = 0L
    private var dFlowVX = 0L; private var dFlowVY = 0L; private var dComAccX = 0L; private var dComAccY = 0L; private var dOrgDrift2 = 0L
    private var dParent = 0L
    private var dCalmZero = 0L
    private var dContactRamp = 0L; private var dCtImmune = 0L
    private var dConRest = 0L; private var dConCellScale = 0L; private var dMuscleScale = 0L; private var dGrowTarget = 0L
    private var dTriRest2 = 0L; private var dTriCellScale = 0L
    private var dOrientHits = 0L

    /**
     * Залить выгрузку (повторный вызов — поверх прежних массивов в той же памяти карты, UploadPool) и записать DeviceWorld. Липучки прежнего
     * мира сбрасываются: их концы — номера частиц того мира ([joints] — после заливки).
     */
    fun upload(export: SubstepExport, blocked: BooleanArray? = null, patch: RefreshRanges? = null, resync: Boolean = false) {
        // Посреди тика ([midTick]) липучки тика остаются: их залил вход тика.
        if (!midTick) clearJoints()
        e = export
        // Посреди тика ([midTick]) признак упоров — прежний, его дополняет noteFixedAmong по задетым частицам. Иначе — по всем
        // частицам, затем по вершинам контура (limitFixedTo).
        if (!(midTick && patch != null)) {
            fixedPossible = false
            for (i in 0 until export.n) if (export.invMass[i] <= 0.0f) { fixedPossible = true; break }
        }
        // Планы шагов стадий и пределы длины — по наборам на своих местах (PlanPool): заливка целиком раскладывает их заново
        // из выгрузки, заливка по кускам ([patch]) — уже переписала наборы с новой версией ([setPlan]).
        if (patch == null) {
            rebuildPlan(plans[PLAN_LINKS], e.links); rebuildPlan(plans[PLAN_AREAS], e.areas)
            rebuildPlan(plans[PLAN_BENDS], e.bends); rebuildPlan(plans[PLAN_FLAPS], e.flaps)
            rebuildPlan(plans[PLAN_VISC], e.vel.viscosity); rebuildPlan(plans[PLAN_EDGES], e.drag.edges)
            rebuildPlan(plans[PLAN_ORIENT], e.orient.steps)
            limits.rebuild(e.bucketCount, { IntArray(0) }, { b -> e.limItems.copyOfRange(e.limStart[b], e.limStart[b + 1]) })
        }
        for (pool in plans) pool.flush()
        limits.flush()
        val widest = maxOf(plans[PLAN_LINKS].widest, plans[PLAN_AREAS].widest, plans[PLAN_BENDS].widest, plans[PLAN_FLAPS].widest)
        threads = System.getProperty("cuda.threads")?.toIntOrNull() ?: if (widest > 64) 128 else 32
        // Пределы длины кусками по числу нитей: их общая память в ядре — на MAX_THREADS (block.cuh), не меньше варпа.
        require(threads in 32..256 && threads % 32 == 0) { "нитей на блок $threads: нужно кратное 32 от 32 до 256" }
        // Массивы — в пул заливки (UploadPool: память карты переиспользуется, нули — заливкой на карте, всё — одной копией).
        // Массив, который ядра только читают (const в DeviceWorld) и хост между заливками не пишет, — сверкой с прошлой
        // заливкой (cf, ci, cb, cd; кусок 26): на карту только сменившиеся куски. Заливка по кускам ([patch], 29.11): у
        // больших массивов тот же объект, что в прошлой заливке, и на карту — только выгруженные заново отрезки (частиц,
        // связей, треугольников, мест изгибов, створок и рёбер контура); малое — целиком.
        worldPool.begin()
        worldPool.grownFrom = grownFrom
        worldPool.midTick = midTick
        val p = ArrayList<Long>()
        val pP = patch?.particles; val pL = patch?.links; val pT = patch?.triangles; val pI = patch?.triangleIds
        val pB = patch?.bends; val pF = patch?.flaps; val pE = patch?.edges
        // Массивы, которые пишет сама карта (f, i, b, d): после тика Kotlin ([resync], 29.11) их числа у карты негодны —
        // целиком; иначе — по тем же отрезкам. Массивы, которые ядра только читают (cf, ci, cb), — по отрезкам всегда.
        val sP = if (resync) null else pP; val sL = if (resync) null else pL; val sT = if (resync) null else pT
        val sI = if (resync) null else pI
        fun f(a: FloatArray, r: IndexRuns? = null) = worldPool.floatsRuns(a, r).also { p.add(it) }
        // Множители клеток, мягкость и волокно: посреди тика Kotlin меняет их сам (кольца мышц у концов погибшего ребра,
        // killEdge → refreshCellScaleRing) — отрезки задетых тел [force] идут на карту и тогда. Множители, которые ведёт
        // плавность мышц, у Kotlin перед учётом доведены до подшага остановки (deviceCellScaleLerpAt); плавность входа тика с
        // подшага s + 1 пишет их снова, как у Kotlin. Мягкость и волокно плавности нет: у Kotlin они те же, что у карты.
        fun fs(a: FloatArray, r: IndexRuns?, force: IndexRuns?) = worldPool.floatsRuns(a, r, force).also { p.add(it) }
        fun i(a: IntArray, r: IndexRuns? = null, force: IndexRuns? = null) = worldPool.intsRuns(a, r, force).also { p.add(it) }
        fun b(a: ByteArray, r: IndexRuns? = null, force: IndexRuns? = null) = worldPool.bytesRuns(a, r, force).also { p.add(it) }
        fun d(a: DoubleArray, r: IndexRuns? = null, force: IndexRuns? = null) = worldPool.doublesRuns(a, r, force).also { p.add(it) }
        // Пробуждение ударом посреди тика (вариант Б, кусок 3): учёт импульса и дрожь тика разбуженных — от Kotlin.
        val fw = if (midTick) forceWake else null
        fun cf(a: FloatArray, r: IndexRuns? = null) = worldPool.constFloatsRuns(a, r).also { p.add(it) }
        fun ci(a: IntArray, r: IndexRuns? = null) = worldPool.constIntsRuns(a, r).also { p.add(it) }
        fun cb(a: ByteArray, r: IndexRuns? = null) = worldPool.constBytesRuns(a, r).also { p.add(it) }
        fun cd(a: DoubleArray) = worldPool.constDoubles(a).also { p.add(it) }
        fun fz(count: Int) = worldPool.zeros(4L * count).also { p.add(it) }
        fun iz(count: Int) = worldPool.zeros(4L * count).also { p.add(it) }
        fun bz(count: Int) = worldPool.zeros(count.toLong()).also { p.add(it) }
        fun dz(count: Int) = worldPool.zeros(8L * count).also { p.add(it) }
        fun ifill(count: Int, value: Int) = worldPool.fill32(count, value).also { p.add(it) }
        // Конец отрезка набора (кости, пары организма): у сплошной раскладки — следующее начало, то есть тот же массив со
        // сдвигом на одно число.
        fun end() { p.add(p.last() + 4L) }
        // План стадии на местах: начало и конец шагов набора, начала номеров шагов, номера.
        fun plan(pool: PlanPool) { p.add(pool.dGroup); p.add(pool.dGroupEnd); p.add(pool.dStarts); p.add(pool.dItems) }
        // Удержание учёта импульса — байтами: целиком или по отрезкам частиц (тот же массив карты).
        // Новое тело (по кускам): массив растёт копией, хвост — отрезок частиц нового тела (его кладёт выгрузка в [patch]).
        if (sP != null && blockedBytes.size < e.n) {
            val old = blockedBytes
            blockedBytes = old.copyOf(e.n)
            (worldPool.grownFrom ?: java.util.IdentityHashMap<Any, Any>().also { worldPool.grownFrom = it })[blockedBytes] = old
        }
        if (blockedBytes.size != e.n || sP == null) {
            if (blockedBytes.size != e.n) blockedBytes = ByteArray(e.n)
            for (k in 0 until e.n) blockedBytes[k] = if (blocked != null && k < blocked.size && blocked[k]) 1 else 0
        } else sP.forEach { from, to -> for (k in from until to) blockedBytes[k] = if (blocked != null && k < blocked.size && blocked[k]) 1 else 0 }
        // Порядок — как поля DeviceWorld в substep.cu.
        // частицы
        val fm = if (midTick) forceMotion else null
        dPx = fs(e.px, sP, fm); dPy = fs(e.py, sP, fm); dPrevX = f(e.prevX, sP); dPrevY = f(e.prevY, sP)
        dVx = fs(e.vx, sP, fm); dVy = fs(e.vy, sP, fm)
        cf(e.invMass, pP); cf(e.radius, pP); dInContact = b(e.inContact, sP); ci(e.boneOf, pP); cf(e.contactRadius, pP)
        dBlocked = b(blockedBytes, sP, fw)
        dBoneHit = bz(e.memberStart.size - 1); bz(e.n)
        // наборы
        ci(e.firstParticle); cb(e.active)
        // связи
        ci(e.conA, pL); ci(e.conB, pL); dConRest = f(e.conRest, sL); ci(e.conMuscle, pL); dConDeadSlot = cb(e.conDead, pL)
        cb(e.conBoundary, pL); dConCellScale = fs(e.conCellScale, sL, pL); fs(e.conSoftness, sL, pL); fs(e.conFiberC2, sL, pL)
        dMuscleScale = f(e.muscleScaleOf); dGrowTarget = f(e.conGrowTarget, sL); cb(e.conTendon, pL)
        plan(plans[PLAN_LINKS])
        // площади
        ci(e.triA, pT); ci(e.triB, pT); ci(e.triC, pT); dTriRest2 = f(e.triRest2, sT); ci(e.triMuscle, pT)
        dTriCellScale = fs(e.triCellScale, sT, pT); fs(e.triSoftness, sT, pT); dTriAliveSlot = cb(e.triAliveById, pI); ci(e.triId, pT)
        b(e.triFiberById, sI, pI)
        plan(plans[PLAN_AREAS])
        // изгибы
        ci(e.bendA, pB); ci(e.bendB, pB); cf(e.bendRest, pB)
        plan(plans[PLAN_BENDS])
        // створки; мягкий старт касаний хост пишет каждый тик (writeGrowth) — целиком
        ci(e.flapA, pF); ci(e.flapB, pF); ci(e.flapV, pF); cf(e.flapRest, pF); dContactRamp = f(e.contactRamp, sP)
        cf(e.bodyX, pP); cf(e.bodyY, pP)
        plan(plans[PLAN_FLAPS])
        // кости
        ci(e.boneStart); end(); ci(e.boneList); ci(e.memberStart); ci(e.members)
        cf(e.boneQx); cf(e.boneQy); cf(e.matchWeight, pP); fz(e.members.size); fz(e.members.size)
        // пределы длины: список набора на его месте, ближний список — на тех же местах (рабочий)
        p.add(limits.dGroup); p.add(limits.dGroupEnd); p.add(limits.dItems)
        dNearItems = iz(limits.itemRoom); dNearCount = iz(e.bucketCount)
        // результаты
        dErr = iz(1); dEventAt = ifill(e.bucketCount, -1); dCapHits = iz(1)
        dErrAt = worldPool.zeros(4L * SUBSTEPS) // не поле DeviceWorld: флаги после каждого подшага (err_at)
        // скорости и среда
        val v = e.vel
        cb(v.awake, pP); cf(v.dragScale, pP)
        cf(v.cellGrip, pP); cf(v.cellHomeCompliance, pP); cf(v.cellHomeX, pP); cf(v.cellHomeY, pP)
        dBeforeX = f(v.beforeX, sP); dBeforeY = f(v.beforeY, sP)
        dTargetX = d(v.targetX, sP, fw); dTargetY = d(v.targetY, sP, fw); dTargetL = d(v.targetL, sP, fw)
        dSpeedCaps = iz(1); dPeak = iz(1)
        plan(plans[PLAN_VISC])
        // сопротивление среды раз в тик; суммы импульса организмов (comAcc) — рабочие: до первого прохода на карте нули;
        // «серия покоя не началась» хост пишет каждый тик (writeCalmZero) — целиком
        val g = e.drag
        val orgs = g.organismCount; val pairs = g.pairOrg.size
        ci(g.organismOf, pP); dJitterX = fs(g.tickJitterX, sP, fw); dJitterY = fs(g.tickJitterY, sP, fw)
        dAnchorX = f(g.sleepAnchorX, sP); dAnchorY = f(g.sleepAnchorY, sP)
        cf(g.organismMass); dFlowVX = f(g.flowVX); dFlowVY = f(g.flowVY)
        dComAccX = fz(orgs); dComAccY = fz(orgs); dCalmZero = b(g.calmZero)
        dOrgDrift2 = fz(orgs)
        ci(g.pairOrg); ci(g.pairFrom); ci(g.pairTo); ci(g.orgPairStart); end()
        dz(pairs); dz(pairs); bz(pairs); fz(pairs)
        plan(plans[PLAN_EDGES]); ci(g.boundA, pE); ci(g.boundB, pE)
        // учёт импульса за тик: суммы групп по корню (как у TickMomentum); куски сумм, число отрезков «кусок × группа» в
        // куске и сами отрезки на местах chunkFrom + номер (корень, шесть сумм, удержание) — рабочие; последняя частица
        // группы (−1 — до сплющивания). Корни групп (parent) заливка по кускам не трогает: у бодрствующих их ставит начало
        // тика, у спящих их не читает ни одно ядро (fillParticles).
        val mo = e.momentum
        cb(mo.outside, pP); dParent = i(mo.parent, if (patch != null) IndexRuns() else null, fw); i(mo.orgFirst)
        repeat(7) { dz(e.n) } // масса, центр x и y, импульс x и y, момент, инерция
        cd(doubleArrayOf(mo.minArm2))
        ci(mo.chunkFrom); ci(mo.chunkTo); iz(mo.chunkFrom.size)
        iz(e.n); dz(6 * e.n); bz(e.n)
        ifill(e.n, -1)
        // ориентация контура
        val o = e.orient
        plan(plans[PLAN_ORIENT]); ci(o.boundOpp, pE); cb(o.orientation, pE)
        dOrientHits = iz(1)
        // частицы касаний для скоростей (кусок 5г): помечает markTouched, до того — никто
        bz(e.n)
        worldPool.flush()
        worldPool.midTick = false
        writeWorld(p)
        // Списки плавности на момент выгрузки: после входов тика полная заливка (тик с рождением) несёт и их. Посреди тика
        // ([midTick]) вход тика уже на карте и применён.
        if (!midTick) tickInput(e.tick)
    }

    /** Планы шагов стадий по наборам на местах (PLAN_* — :physics, SubstepExport.kt) и списки пределов длины. */
    internal val plans = Array(PLAN_STAGES) { PlanPool(cu, uploadStage) }
    private val limits = PlanPool(cu, uploadStage, steps = false)

    /** Удержание учёта импульса байтами по частице (заливка берёт его по отрезкам частиц). */
    private var blockedBytes = ByteArray(0)

    /** Заливка по кускам: набор [b] стадии [stage] получил новый план ([levels] — начала шагов от начала набора, [items]). */
    fun setPlan(stage: Int, b: Int, levels: IntArray, items: IntArray) = plans[stage].set(b, levels, items)

    /** Заливка по кускам: список пределов длины набора [b] — новый. */
    fun setLimits(b: Int, items: IntArray) = limits.set(b, IntArray(0), items)

    /** Новое тело (заливка по кускам): списки пределов длины наборов швов — на новые номера (PlanPool.shiftBuckets). */
    fun shiftLimits(oldSeam: Int, oldBuckets: Int, delta: Int, newBuckets: Int) = limits.shiftBuckets(oldSeam, oldBuckets, delta, newBuckets)

    /**
     * Заливка по кускам с новым телом (29.11): массивы выгрузок этой заливки, выросшие из прежних (новый → прежний; ставит
     * CudaTick.patch на время заливки) — пулы заливки берут из них отрезки и хвост (UploadPool.grownFrom).
     */
    var grownFrom: java.util.IdentityHashMap<Any, Any>? = null

    /** Пул стадии заново из выгрузки целиком: план набора b — его отрезок в StageSteps. */
    private fun rebuildPlan(pool: PlanPool, s: StageSteps) {
        pool.rebuild(s.bucketGroup.size - 1, { b ->
            val g0 = s.bucketGroup[b]; val g1 = s.bucketGroup[b + 1]; val base = s.groupStart[g0]
            IntArray(g1 - g0) { s.groupStart[g0 + it] - base }
        }, { b -> s.items.copyOfRange(s.groupStart[s.bucketGroup[b]], s.groupStart[s.bucketGroup[b + 1]]) })
    }

    // --- вход тика (кусок 4) ---

    private val tickArrays = ReusedDeviceArrays(cu, TICK_INPUT_ARRAYS, uploadStage)
    private var tickPointers: List<Long> = emptyList()
    private var tickInts = IntArray(0)
    private var tickContraction = 0.0f

    /**
     * Вход тика (после PhysicsWorld.stepInputs у Kotlin): списки плавности мышц клеток и дорастания, волокно и мягкость
     * задетых связей и треугольников, цели дорастания, активации мышц-кластеров. Сразу применяется то, что Kotlin уже
     * записал (tick_input); плавность идёт по подшагам ([substepLerps]).
     */
    fun tickInput(t: TickInputExport) {
        val p = ArrayList<Long>(TICK_INPUT_ARRAYS)
        fun f(a: FloatArray) { p.add(tickArrays.floats(p.size, a)) }
        fun i(a: IntArray) { p.add(tickArrays.ints(p.size, a)) }
        fun b(a: ByteArray) { p.add(tickArrays.bytes(p.size, a)) }
        // Порядок — как поля TickInput в substep.cu.
        i(t.scaleLink); f(t.scaleLinkFrom); f(t.scaleLinkTo); f(t.scaleLinkC2); f(t.scaleLinkSoft)
        i(t.scaleTri); f(t.scaleTriFrom); f(t.scaleTriTo); i(t.scaleTriId); b(t.scaleTriFiber); f(t.scaleTriSoft)
        i(t.growLink); f(t.growLinkFrom); f(t.growLinkTo); f(t.growLinkTarget)
        i(t.growTri); f(t.growTriFrom); f(t.growTriTo)
        f(t.activationPrev); f(t.activation)
        tickPointers = p
        tickInts = intArrayOf(t.scaleLink.size, t.scaleTri.size, t.growLink.size, t.growTri.size, t.activation.size,
            t.fibersOn.i(), t.softnessOn.i())
        tickContraction = t.contraction
        lerpsClearedOn = false
        // Вход тика и всё, что хост записал на карту перед ним (положения и скорости, покой, дорастание — writeMotion и
        // соседи), — одной копией (кусок 27): прежде ~35 копий по одной на тик.
        uploadStage.flush()
        writeTick()
        val n = maxOf(tickInts[0], tickInts[1], tickInts[2])
        if (n > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(tickInputKernel, (n + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
    }

    /**
     * Начало подшага [step]: активация мышц-кластеров, плавность мышц клеток и дорастания. После последнего подшага тика
     * списки пустеют, как у Kotlin (активации остаются: Kotlin пересчитывает их каждый подшаг из тех же чисел).
     */
    fun substepLerps(step: Int) {
        // В графе тика ([lerpsFixed]) запуск один на все тики, а входы тика разные: на наибольший размер списков (ядро само
        // сверяет границы каждого), и вход тика внутри тика не переписывается (его и так заливает каждый тик).
        val n = if (lerpsFixed) maxOf(e.muscleScaleOf.size, e.conRest.size, e.triRest2.size)
                else maxOf(tickInts[0], tickInts[1], tickInts[2], tickInts[3], tickInts[4])
        // Шагом сетки до длиннейшего списка тика (substep_lerps читает длины из TickInput): сетка по месту, но не больше GRID_CAP.
        if (n > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(lerpsKernel, minOf((n + PARTICLE_THREADS - 1) / PARTICLE_THREADS, GRID_CAP), PARTICLE_THREADS, 0,
                KernelArgs(stack, 2).int(step).int(SUBSTEPS).done())
        }
        if (!lerpsFixed && step == SUBSTEPS - 1 && (tickInts[0] or tickInts[1] or tickInts[2] or tickInts[3]) != 0) {
            // Досчёт тика (вариант Б) мог поставить этот подшаг за остановкой карты: тогда списки вернёт [undoLastLerps].
            for (k in 0..3) { lerpsCleared[k] = tickInts[k]; tickInts[k] = 0 }
            lerpsClearedOn = true
            writeTick()
        }
    }

    /**
     * Последний подшаг поставлен за остановкой карты (вариант Б): его ядра прошли холостыми, а очистку списков плавности
     * хост уже сделал — списки снова те, что до неё, и настоящий последний подшаг после досчёта их применит. Досчёт ставит
     * подшаг, пока карта считает прежний, и смотрит остановку прошлого: успеет ли он увидеть остановку на предпоследнем до
     * того, как поставит последний, зависит от времени. 30.11: без этого последний подшаг после досчёта иногда шёл без
     * плавности мышц и дорастания, и запись роста на карте расходилась со своим же повтором на карте (bugReplayCheck
     * -PrecordGpu=1 -PspawnGrid=4 -PgrowTicks=1500 -PhashPeriod=1: тик 425, 427, 1356 — каждый раз другой).
     */
    fun undoLastLerps() {
        if (!lerpsClearedOn) return
        for (k in 0..3) tickInts[k] = lerpsCleared[k]
        lerpsClearedOn = false
        writeTick()
    }

    /** Длины списков плавности до очистки на последнем подшаге и признак, что очистка была в этом тике ([undoLastLerps]). */
    private val lerpsCleared = IntArray(4)
    private var lerpsClearedOn = false

    /** TickInput: тот же порядок, что в substep.cu; проверка — tick_probe. */
    private fun writeTick() {
        val floats = floatArrayOf(tickContraction)
        val size = (8L * tickPointers.size + 4L * (tickInts.size + floats.size) + 7) / 8 * 8
        check(size == tickBytes) { "TickInput: на карте $tickBytes байт, а у хоста $size — поля разошлись с substep.cu" }
        val buf = MemoryUtil.memCalloc(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        try {
            for (ptr in tickPointers) buf.putLong(ptr)
            for (v in tickInts) buf.putInt(v)
            for (v in floats) buf.putFloat(v)
            buf.flip()
            cu.upload(tickAddress, buf, size)
        } finally { MemoryUtil.memFree(buf) }
        // Раскладка от запуска к запуску не меняется: проверки на первой записи хватает (проба ждёт карту — раз в тик дорого).
        if (!tickProbed) { probeOf(tickProbeKernel, tickPointers, tickInts, floats, tickBytes, "TickInput"); tickProbed = true }
    }

    private var tickProbed = false

    // --- касания: позиционный проход (кусок 5в) ---

    private var ce: ContactExport? = null
    private var ctM = 0; private var ctNb = 0; private var ctTable = 0; private var ctBackwards = false
    private var ctCap = 0; private var dCtDir = 0L
    private var dCtNx = 0L; private var dCtNy = 0L; private var dCtLamTot = 0L; private var dCtLamInit = 0L; private var dCtLam = 0L
    private var dCtKind = 0L; private var dCtKill = 0L; private var dCtPressure = 0L; private var dCtPressureN = 0L
    private var dCtBoneM = 0L; private var dCtBoneCx = 0L; private var dCtBoneCy = 0L; private var dCtBoneI = 0L
    private var contactProbed = false
    private var dRsHits = 0L

    /** Сколько касаний отскок толкнул с заливки касаний. */
    fun restitutionHits(): Int { val a = IntArray(1); if (dRsHits != 0L) cu.readInts(dRsHits, a); return a[0] }

    /**
     * Список касаний подшага (после подготовки у Kotlin) и всё, что читает позиционный проход: заливается рядом с миром
     * (мир — [upload]). Направление обхода — уже переключённое, как в начале solveContacts.
     *
     * С подготовкой ([build]: CCD — кусок 5ж, сборка — 5е) список Kotlin не заливается: место под касания — по числу
     * ближних пар (касаний не больше), CCD делает [contactCcd], сам список и его длину даёт [contactBuild]. Остальное из [x]
     * (по частице, по кости, глубокие с начала подшага для позиционного прохода) — как без подготовки.
     *
     * Цепочка тика ([chain], кусок 7): касания заливаются один раз и живут на карте; ближние пары — список пар широкой
     * фазы [chain] (её место — место касаний), их число — её счётчик на карте; запись покоя пары карта ищет сама.
     */
    fun contactUpload(x: ContactExport, build: ContactPrepareExport? = null, chain: CudaBroadphase? = null, patch: RefreshRanges? = null,
                      resync: Boolean = false) {
        contactPool.begin()
        contactPool.grownFrom = grownFrom
        // Посреди тика (вариант Б): давление, границы отсева, списки и счётчики касаний — карты, как есть.
        contactPool.midTick = midTick
        ce = x; cb = build
        require(chain == null || build != null) { "цепочке тика нужна подготовка касаний" }
        val m = if (build != null) 0 else x.count
        val cap = if (chain != null) chain.pairRoom else if (build != null) maxOf(1, build.nearN) else m
        ctCap = cap
        val n = e.n; val nb = x.boneM.size
        ctM = m; ctNb = nb
        ctBackwards = if (x.sweepFlip) !x.backwards else x.backwards
        // Таблица «кость — сосед»: ключей не больше касаний с клеткой кости. В цепочке место касаний огромно (16 пар на вершину
        // контура), а таблицу чистят каждый подшаг — по клеткам костей (8 соседей на клетку с запасом); полна — флаг 1024.
        val boneMembers = if (e.memberStart.isEmpty()) 0 else e.memberStart.last()
        val btKeys = if (chain != null) minOf(cap, 8 * boneMembers + 64) else cap
        var table = 64
        while (table < 4 * maxOf(1, btKeys)) table *= 2
        ctTable = table
        // Массивы — в пул заливки (UploadPool): нули и заполнители — заливкой на карте, порядок указателей тот же.
        val p = ArrayList<Long>()
        // Заливка по кускам ([patch], 29.11): массивы по частице и строки пар покоя и рёбер контура — те же объекты, на карту
        // только отрезки задетых тел; состояние, которое карта ведёт сама (давление, границы отсева, неуязвимость), — не трогается.
        val pP = patch?.particles; val pR = patch?.restRecords; val pB = patch?.bndRecords; val pNone = patch?.none
        fun f(a: FloatArray, r: IndexRuns? = null) = contactPool.floatsRuns(a, r).also { p.add(it) }
        fun i(a: IntArray, r: IndexRuns? = null) = contactPool.intsRuns(a, r).also { p.add(it) }
        fun b(a: ByteArray, r: IndexRuns? = null) = contactPool.bytesRuns(a, r).also { p.add(it) }
        // Только читают ядра (const в ContactWorld) — сверкой с прошлой заливкой (кусок 26).
        fun cf(a: FloatArray, r: IndexRuns? = null) = contactPool.constFloatsRuns(a, r).also { p.add(it) }
        fun ci(a: IntArray, r: IndexRuns? = null) = contactPool.constIntsRuns(a, r).also { p.add(it) }
        fun cb(a: ByteArray, r: IndexRuns? = null) = contactPool.constBytesRuns(a, r).also { p.add(it) }
        fun raw(bytes: Long) = contactPool.take(bytes).also { p.add(it) }
        fun fz(count: Int) = contactPool.zeros(4L * count).also { p.add(it) }
        fun iz(count: Int) = contactPool.zeros(4L * count).also { p.add(it) }
        fun bz(count: Int) = contactPool.zeros(count.toLong()).also { p.add(it) }
        fun ifill(count: Int, value: Int) = contactPool.fill32(count, value).also { p.add(it) }
        fun iRoom(a: IntArray, roomCount: Int) = contactPool.intsRoom(a, roomCount).also { p.add(it) }
        // Список касаний: от Kotlin или пустое место под сборку.
        fun listI(a: IntArray) = if (build != null) iz(cap) else i(a)
        fun listF(a: FloatArray) = if (build != null) fz(cap) else f(a)
        fun listB(a: ByteArray) = if (build != null) bz(cap) else b(a)
        // Порядок — как поля ContactWorld в substep.cu.
        dCtI = listI(x.cI); dCtJ = listI(x.cJ); dCtNx = listF(x.nx); dCtNy = listF(x.ny); dCtRR = listF(x.rr)
        dCtLamTot = listF(x.lamTot); dCtLamInit = listF(x.lamInit)
        dCtLam = fz(cap)
        dCtKind = listB(x.kind); dCtBone = listB(x.bone)
        fz(cap); fz(cap); fz(cap); fz(cap); bz(cap)
        // неуязвимость делящихся хост пишет каждый тик (writeGrowth) — целиком
        cf(x.contactRadius, pP); ci(x.orgKey, pP); dCtImmune = b(x.immune, pNone); dCtKill = bz(n)
        iz(n); iz(n + 1); iz(n); iz(2 * maxOf(1, cap))
        fz(n); fz(n); fz(n); fz(n); iz(n)
        dCtPressure = f(if (x.pressureOn) x.pressure else FloatArray(0), pNone); dCtPressureN = i(if (x.pressureOn) x.pressureN else IntArray(0), pNone)
        dCtBoneM = f(x.boneM); dCtBoneCx = f(x.boneCx); dCtBoneCy = f(x.boneCy); dCtBoneI = f(x.boneI)
        // Таблица «кость — сосед»: ключи — пусто (все единицы, BT_EMPTY), счёты — нули; занятые ячейки и их число (кусок 20:
        // ct_bt_clear чистит только их, а не всю таблицу каждый подшаг).
        ifill(2 * table, -1); iz(table); raw(4L * table); iz(1)
        ci(x.startDeep)
        // отскок (кусок 5г)
        // скорости сближения, наименьшее ожидающее касание у частицы, список ожидающих (две половины: эта волна и следующая,
        // кусок 22), импульс, нормаль, признаки
        dCtVn = listF(x.vn); iz(n); raw(8L * maxOf(1, cap)); fz(cap); fz(cap); fz(cap)
        bz(cap)
        iz(2 * maxOf(1, cap)); fz(nb); fz(nb); fz(nb); bz(nb)
        dRsHits = iz(1)
        // записи костей для rs_bones (кусок 18): кость записи, их число, по кости — первая и последняя запись (нет — MAX, −1)
        iz(2 * maxOf(1, cap)); iz(1); ifill(nb, Int.MAX_VALUE); ifill(nb, -1)
        // упоры в неподвижное (кусок 5к): список упоров, их число и число толкнувших (к отскоку), упоры мягкой клетки за
        // проход; к отскоку — толкнувшие упоры, толчок, нормаль и концы каждого
        iz(cap); dFxCount = iz(2); iz(n); iz(cap)
        fz(cap); fz(cap); fz(cap); bz(cap)
        fixedCount = 0
        // сборка (кусок 5е): ближние пары, записи покоя, по паре — флаг, расстояние касания и место; число касаний
        val near = if (chain != null) cap else build?.nearN ?: 0
        if (chain != null) { p.add(chain.pairAPtr); p.add(chain.pairBPtr); ifill(cap, -2) }
        else { ci(build?.nearA ?: IntArray(0)); ci(build?.nearB ?: IntArray(0)); ci(build?.nearRestSlot ?: IntArray(0)) }
        ci(build?.restStart ?: IntArray(0), pP); ci(build?.restOther ?: IntArray(0), pR); cf(build?.restDist ?: FloatArray(0), pR)
        cb(build?.restSpacing ?: ByteArray(0), pR)
        dCbFlag = iz(near); dCbRR = fz(near); iz(near); dCbCount = iz(1)
        // CCD (кусок 5ж): вершины контура; по клетке — время удара, дерево островов, метка; задетые клетки; по кости — время,
        // представитель, порядок задетых; суммы островов; состояние
        val verts = build?.verts ?: IntArray(0)
        ci(verts); fz(n); iz(n); dCcdDeep = bz(n); iz(maxOf(1, verts.size))
        fz(nb); iz(nb); iz(nb); fz(n); fz(n); fz(n)
        // [4] — есть глубокие с начала подшага (их метит CCD; без CCD на карте — по списку Kotlin): без них и без касаний
        // массы костей не пересчитываются (updateBones)
        dCcdState = i(IntArray(5).also { if (x.startDeep.isNotEmpty()) it[4] = 1 })
        // обрезка варпами (кусок 18): по кости — первая задетая клетка (её ставит ccd_reset), по задетой клетке — корень её
        // острова, по корню острова — первая и последняя задетая клетка (нет — MAX и −1; после обрезки их снова так ставят)
        ifill(nb, Int.MAX_VALUE); iz(maxOf(1, verts.size)); ifill(n, Int.MAX_VALUE); ifill(n, -1)
        // Признаки и места задетых для списка CCD (ccdList) — не поля ContactWorld: мимо списка указателей.
        ccdVerts = verts.size
        dCcdFlag = contactPool.zeros(4L * maxOf(1, ccdVerts))
        dCcdStart = contactPool.zeros(4L * maxOf(1, ccdVerts))
        ccdTiles = maxOf(1, (ccdVerts + 4095) / 4096)
        dCcdScanPart = contactPool.take(4L * ccdTiles)
        // поиск пробоя (кусок 5з): рёбра контура, подвижные вершины, границы отсева, группы касаний и клетки без касаний;
        // по паре — число и место её рёбер; найденные рёбра (места на max(64, пар) — их бывают единицы); список пробитых
        // рёбер (уже лежащие в нём и место под найденные); состояние
        val pcCap = if (build != null) maxOf(64, near) else 0
        val pierce0 = build?.pierceA ?: IntArray(0)
        ci(build?.bndStart ?: IntArray(0), pP); ci(build?.bndEnd ?: IntArray(0), pP); ci(build?.bndOther ?: IntArray(0), pB)
        ci(build?.bndOpp ?: IntArray(0), pB); ci(build?.movers ?: IntArray(0))
        // Границы отсева ведёт карта; после тика Kotlin ([resync]) — его числа, целиком.
        val pS = if (resync) null else pNone
        dPReach = f(build?.pierceReach ?: FloatArray(0), pS); dPMove = f(build?.pierceMove ?: FloatArray(0), pS)
        ci(build?.cellGroup ?: IntArray(0), pP); cb(build?.noContact ?: ByteArray(0), pP)
        iz(near); iz(near); iz(2 * pcCap)
        dPierceA = iRoom(pierce0, pierce0.size + pcCap); dPierceB = iRoom(build?.pierceB ?: IntArray(0), pierce0.size + pcCap)
        dPierceState = iz(2)
        // счётчики на карте (кусок 7): касаний (у сборки — её итог), ближних пар (в цепочке — пар широкой фазы), направление
        if (build != null) p.add(dCbCount) else i(intArrayOf(m))
        if (chain != null) p.add(chain.pairCountPtr) else i(intArrayOf(near))
        dCtDir = i(intArrayOf(ctBackwards.i()))
        iz(maxOf(n, cap) / SCAN_TILE + 2) // суммы плиток многоблочных сканов
        ctPointers = p
        ctInts = intArrayOf(m, ctBackwards.i(), x.killOn.i(), x.bonesOn.i(), x.pressureOn.i(), x.startDeep.size, table - 1, nb,
            near, (build?.restOn ?: false).i(), (build?.orgOn ?: false).i(), (build?.rampOn ?: false).i(), verts.size,
            (build?.pierceOn ?: false).i(), (build?.boundsNow ?: false).i(), build?.movers?.size ?: 0,
            (build?.cellGroup != null).i(), (build?.noContact != null).i(), pierce0.size, pcCap)
        ctFloats = floatArrayOf(x.killDepth, x.minBoneArm2, x.cap, x.omegaPair, x.compliance, e.h, x.restitution,
            build?.ccdCore ?: 0.0f, build?.ccdGate ?: 0.0f, build?.minMove ?: 0.0f)
        contactPool.flush()
        contactPool.midTick = false
        writeContactWorld()
    }

    private var dPReach = 0L; private var dPMove = 0L; private var dPierceA = 0L; private var dPierceB = 0L
    private var dPierceState = 0L

    /**
     * Пробитые за подшаг рёбра в цепочке (вариант Б, кусок 2): в списке карты — после лежавших там с заливки (pierceN0), в
     * порядке списка (по парам, без повторов — как у Kotlin). Концы рёбер.
     */
    fun chainPierceNew(): Pair<IntArray, IntArray> {
        if (dPierceState == 0L || ctInts.size <= 18) return IntArray(0) to IntArray(0)
        val s = IntArray(2); cu.readInts(dPierceState, s)
        val from = ctInts[18]
        if (s[1] <= from) return IntArray(0) to IntArray(0)
        val a = IntArray(s[1]); val b = IntArray(s[1])
        cu.readInts(dPierceA, a, s[1]); cu.readInts(dPierceB, b, s[1])
        return a.copyOfRange(from, s[1]) to b.copyOfRange(from, s[1])
    }

    /**
     * Заливка посреди тика после гибели касанием или пробоя (вариант Б, кусок 2): положения и скорости задетых тел — от
     * Kotlin (их устройство перенесло с карты, учёт сдвинул отломки и заморозил погибших). null — массивы карты как есть.
     */
    var forceMotion: IndexRuns? = null

    /**
     * Заливка посреди тика после пробуждения ударом (вариант Б, кусок 3): разбуженные частицы — их учёт импульса (корень
     * группы — сама частица, удержание, цели ноль: TickMomentum.admitFrozen) и дрожь тика (место пробуждения) от Kotlin.
     */
    var forceWake: IndexRuns? = null

    /**
     * Поиск пробоя на карте (findPierce, кусок 5з; после [contactCcd] — по положениям после обрезки): границы отсева, когда
     * обновляется список пар, пробитые рёбра по парам в порядке пар, список без повторов. Возвращает длину списка
     * пробитых рёбер (читается с карты).
     */
    fun contactPierce(): Int {
        val b = cb ?: error("касания залиты без подготовки")
        if (!b.pierceOn) return b.pierceA.size
        fun run(kernel: Long, count: Int) = MemoryStack.stackPush().use { stack ->
            cu.launch(kernel, (count + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
        if (b.boundsNow && b.movers.isNotEmpty()) run(pcBoundsKernel, b.movers.size)
        if (b.nearN > 0) {
            run(pcCountKernel, b.nearN)
            MemoryStack.stackPush().use { stack -> cu.launch(pcScanKernel, 1, 1024, 0, KernelArgs(stack, 0).done()) }
            run(pcWriteKernel, b.nearN)
        }
        MemoryStack.stackPush().use { stack -> cu.launch(pcListKernel, 1, 1, 0, KernelArgs(stack, 0).done()) }
        val s = IntArray(2); cu.readInts(dPierceState, s)
        pierceFound = s[0]; pierceCount = s[1]
        return s[1]
    }

    private var pierceCount = 0

    /** Пробитых рёбер, найденных последним [contactPierce] по парам, с повторами (до отсева повторов в список). */
    var pierceFound = 0; private set

    /** Список пробитых рёбер на карте после [contactPierce]: концы рёбер в порядке списка. */
    fun pierceList(): Pair<IntArray, IntArray> {
        val a = IntArray(pierceCount); val bb = IntArray(pierceCount)
        if (pierceCount > 0) { cu.readInts(dPierceA, a, pierceCount); cu.readInts(dPierceB, bb, pierceCount) }
        return a to bb
    }

    /** Границы отсева пробоя на карте (по частице): граница поиска и сдвиг за подшаг. */
    fun pierceBounds(): Pair<FloatArray, FloatArray> {
        val n = e.n
        val r = FloatArray(n); val m = FloatArray(n)
        if ((cb?.pierceReach?.size ?: 0) == n && n > 0) { cu.readFloats(dPReach, r, n); cu.readFloats(dPMove, m, n) }
        return r to m
    }

    private var dCcdDeep = 0L; private var dCcdState = 0L

    /**
     * CCD подшага на карте (ccdClamp, кусок 5ж; касания залиты [contactUpload] с подготовкой, до сборки [contactBuild]):
     * по ближней паре — метка «глубоко с начала подшага», время удара и остров; при ударе — обрезка одной нитью по
     * задетым клеткам в порядке контура. Признак удара читается с карты (без удара обрезки нет). Возвращает состояние:
     * обрезанных клеток, задетых клеток, задетых костей.
     */
    fun contactCcd(): IntArray {
        val b = cb ?: error("касания залиты без подготовки")
        val state = IntArray(4)
        val cells = maxOf(b.verts.size, ctNb)
        if (cells > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(ccdResetKernel, (cells + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
        if (b.nearN > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(ccdPairsKernel, (b.nearN + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
        cu.readInts(dCcdState, state)
        if (state[0] != 0) {
            ccdList()
            ccdFinish()
            cu.readInts(dCcdState, state)
        }
        return intArrayOf(state[1], state[2], state[3])
    }

    /** Метки «глубоко с начала подшага» после [contactCcd], по частице. */
    fun ccdDeep(): ByteArray = readBytes(dCcdDeep, e.n)

    private var cb: ContactPrepareExport? = null
    private var ctPointers: List<Long> = emptyList()
    private var ctInts = IntArray(0)
    private var ctFloats = FloatArray(0)
    private var dCtI = 0L; private var dCtJ = 0L; private var dCtRR = 0L; private var dCtBone = 0L; private var dCtVn = 0L
    private var dCbFlag = 0L; private var dCbRR = 0L; private var dCbCount = 0L

    /** ContactWorld: тот же порядок, что в substep.cu (первое число — длина списка касаний); проверка — contact_probe. */
    private fun writeContactWorld() {
        val p = ctPointers; val ints = ctInts; val floats = ctFloats
        val size = (8L * p.size + 4L * (ints.size + floats.size) + 7) / 8 * 8
        check(size == contactBytes) { "ContactWorld: на карте $contactBytes байт, а у хоста $size — поля разошлись с substep.cu" }
        val buf = MemoryUtil.memCalloc(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        try {
            for (ptr in p) buf.putLong(ptr)
            for (v in ints) buf.putInt(v)
            for (v in floats) buf.putFloat(v)
            buf.flip()
            cu.upload(contactAddress, buf, size)
        } finally { MemoryUtil.memFree(buf) }
        if (!contactProbed) { probeOf(contactProbeKernel, p, ints, floats, contactBytes, "ContactWorld"); contactProbed = true }
    }

    /**
     * Сборка касаний подшага на карте (buildContacts, кусок 5е; касания залиты [contactUpload] со сборкой): флаг и
     * расстояние касания на ближнюю пару, места касаний префиксной суммой, запись по местам — порядок пар. Число касаний
     * читается с карты (по нему — размеры запусков касаний) и пишется в ContactWorld; его же функция и возвращает.
     */
    fun contactBuild(): Int {
        val b = cb ?: error("касания залиты без сборки")
        var count = 0
        if (b.nearN > 0) {
            val blocks = (b.nearN + PARTICLE_THREADS - 1) / PARTICLE_THREADS
            MemoryStack.stackPush().use { stack -> cu.launch(cbFlagsKernel, blocks, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done()) }
            MemoryStack.stackPush().use { stack -> cu.launch(cbScanKernel, 1, 1024, 0, KernelArgs(stack, 0).done()) }
            MemoryStack.stackPush().use { stack -> cu.launch(cbWriteKernel, blocks, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done()) }
            val a = IntArray(1); cu.readInts(dCbCount, a); count = a[0]
        }
        ctM = count
        ctInts[0] = count
        writeContactWorld()
        return count
    }

    /** Список касаний на карте (после сборки или как залит): всё, что пишет writeContact. */
    class ContactList(val cI: IntArray, val cJ: IntArray, val nx: FloatArray, val ny: FloatArray, val rr: FloatArray,
                      val kind: ByteArray, val bone: ByteArray, val vn: FloatArray, val lam: FloatArray, val lamTot: FloatArray,
                      val lamInit: FloatArray)

    /** По ближней паре после сборки: касается ли и её расстояние упора (у пары дальше суммы радиусов — сама сумма). */
    fun buildPairs(): Pair<IntArray, FloatArray> {
        val near = cb?.nearN ?: 0
        val flags = IntArray(near); val rr = FloatArray(near)
        if (near > 0) { cu.readInts(dCbFlag, flags, near); cu.readFloats(dCbRR, rr, near) }
        return flags to rr
    }

    fun contactList(): ContactList {
        val m = ctM
        fun floats(ptr: Long) = FloatArray(m).also { if (m > 0) cu.readFloats(ptr, it, m) }
        fun ints(ptr: Long) = IntArray(m).also { if (m > 0) cu.readInts(ptr, it, m) }
        return ContactList(ints(dCtI), ints(dCtJ), floats(dCtNx), floats(dCtNy), floats(dCtRR), readBytes(dCtKind, m),
            readBytes(dCtBone, m), floats(dCtVn), floats(dCtLam), floats(dCtLamTot), floats(dCtLamInit))
    }

    private var dFxCount = 0L

    /** Упоров в неподвижное в последнем позиционном проходе (читается с карты после их списка). */
    var fixedCount = 0; private set

    /** Упоров, толкнувших в последнем позиционном проходе: столько прошло через их отскок (fx_restitution). */
    fun fixedPushed(): Int { val a = IntArray(2); if (dFxCount != 0L) cu.readInts(dFxCount, a); return a[1] }

    private fun run(kernel: Long, count: Int, threads: Int = PARTICLE_THREADS) {
        if (count <= 0) return
        MemoryStack.stackPush().use { stack -> cu.launch(kernel, (count + threads - 1) / threads, threads, 0, KernelArgs(stack, 0).done()) }
    }

    /** Варп на кость ([nb] костей шагом сетки, блок CUDA — один варп): ct_bones. */
    private fun boneWarps(kernel: Long, nb: Int) {
        if (nb <= 0) return
        MemoryStack.stackPush().use { stack -> cu.launch(kernel, minOf(nb, RIGID_GRID), 32, 0, KernelArgs(stack, 0).done()) }
    }

    /** Запуск по частице или касанию с одним числом-аргументом ядра. */
    private fun runWith(kernel: Long, count: Int, arg: Int, threads: Int = PARTICLE_THREADS) {
        if (count <= 0) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(kernel, (count + threads - 1) / threads, threads, 0, KernelArgs(stack, 1).int(arg).done())
        }
    }

    /**
     * Запуск ядра с обходом шагом сетки (GRID_EACH в substep.cu): сетка — по месту [room], но не больше [GRID_CAP] блоков;
     * нить идёт по своим элементам до числа на карте. [arg] — единственный аргумент ядра или null.
     */
    private fun runEach(kernel: Long, room: Int, arg: Int? = null) {
        if (room <= 0) return
        val blocks = minOf((room + PARTICLE_THREADS - 1) / PARTICLE_THREADS, GRID_CAP)
        MemoryStack.stackPush().use { stack ->
            val args = if (arg == null) KernelArgs(stack, 0) else KernelArgs(stack, 1).int(arg)
            cu.launch(kernel, blocks, PARTICLE_THREADS, 0, args.done())
        }
    }

    /**
     * Списки частиц прохода, суммы с потолком, урезание множителей, приложение, кости целиком (вторая половина
     * solveContacts / прохода упоров): касаний — на [cap], [fixedPass] 1 — проход упоров (без упоров ядра сразу выходят).
     */
    /**
     * Многоблочный скан (tick.cuh): [which] 0 — списки частиц (по [room] = частицам), 1 — касания сборки, 2 — рёбра пробоя
     * (по месту пар); [fixedPass] — проход упоров (без упоров сразу выходит).
     */
    private fun scanMulti(which: Int, fixedPass: Int, room: Int) {
        // Плитки — по очереди на ограниченной сетке (scan_tiles, scan_apply; кусок 21): по месту пар их тысячи.
        val tiles = minOf(maxOf(1, (room + SCAN_TILE - 1) / SCAN_TILE), SCAN_GRID)
        MemoryStack.stackPush().use { stack -> cu.launch(scanTilesKernel, tiles, 1024, 0, KernelArgs(stack, 2).int(which).int(fixedPass).done()) }
        MemoryStack.stackPush().use { stack -> cu.launch(scanPartialsKernel, 1, 1024, 0, KernelArgs(stack, 2).int(which).int(fixedPass).done()) }
        MemoryStack.stackPush().use { stack -> cu.launch(scanApplyKernel, tiles, 1024, 0, KernelArgs(stack, 2).int(which).int(fixedPass).done()) }
    }

    private fun passForces(cap: Int, n: Int, nb: Int, bonesOn: Boolean, fixedPass: Int) {
        runEach(ctCountKernel, cap, fixedPass)
        scanMulti(0, fixedPass, n)
        runEach(ctFillKernel, cap, fixedPass)
        runEach(ctAccumulateKernel, n, fixedPass)
        runEach(ctCapKernel, cap, fixedPass)
        runEach(ctApplyKernel, n, fixedPass)
        // Кости целиком: варп на кость (ct_rigid), кости шагом сетки — сетка не больше RIGID_GRID блоков.
        if (bonesOn && nb > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(ctRigidKernel, minOf(nb, RIGID_GRID), 32, 0, KernelArgs(stack, 1).int(fixedPass).done())
        }
    }

    /**
     * Позиционный проход касаний (solveContacts): массы костей, счёт касаний «кость — сосед», гибель глубоких с начала
     * подшага, решение касаний, списки частиц, суммы с потолком, урезание множителей, приложение, кости целиком; затем
     * упоры в неподвижное ([fixedSweeps]).
     */
    fun contactSolve() {
        val x = ce ?: return
        val n = e.n; val m = ctM; val nb = ctNb
        run(ctClearKernel, n)
        val bones = x.bonesOn && nb > 0
        if (bones && (m > 0 || x.startDeep.isNotEmpty())) boneWarps(ctBonesKernel, nb)
        if (bones && m > 0) { one(ctBtClearKernel, 1024); run(ctBtCountKernel, m) }
        if (x.killOn) run(ctStartDeepKernel, x.startDeep.size)
        if (m == 0) return
        run(ctSolveKernel, m)
        passForces(m, n, nb, x.bonesOn, 0)
        fixedSweeps(x, n, m, nb)
    }

    /**
     * Упоры в неподвижное (solveFixedContacts, кусок 5к) после общего прохода: список упоров одним блоком, их число
     * читается с карты (нет упоров — нет и проходов); затем FIXED_SWEEPS проходов: упоры мягкой клетки, решение упоров,
     * списки частиц, суммы с потолком (в порядке упоров, без обратного обхода), урезание множителей, приложение, кости
     * целиком. Kotlin останавливается на проходе, который никого не сдвинул; карта идёт все проходы — проход после такого
     * пишет то же самое (те же положения, те же множители).
     */
    private fun fixedSweeps(x: ContactExport, n: Int, m: Int, nb: Int) {
        MemoryStack.stackPush().use { stack -> cu.launch(fxListKernel, 1, 1024, 0, KernelArgs(stack, 0).done()) }
        val a = IntArray(2); cu.readInts(dFxCount, a); fixedCount = a[0]
        val stops = fixedCount
        if (stops == 0) return
        for (sweep in 0 until FIXED_SWEEPS) {
            run(fxSweepClearKernel, maxOf(n, m))
            runWith(fxZKernel, stops, 0); runWith(fxZKernel, stops, 1)
            runWith(fxSolveKernel, stops, sweep)
            passForces(m, n, nb, x.bonesOn, 1)
        }
    }

    /**
     * Частицы касаний для быстрого прохода скоростей (markVelocityTouched): концы касаний подшага и, при жёстких костях,
     * целиком их кости. Зовётся только перед быстрым проходом, как в Kotlin; до того пометок нет (ct_clear).
     */
    fun markTouched() {
        val m = ctM
        if (ce == null || m == 0) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(rsTouchedKernel, (m + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
        if (ctNb > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(rsTouchedBonesKernel, (ctNb + ORG_THREADS - 1) / ORG_THREADS, ORG_THREADS, 0, KernelArgs(stack, 0).done())
        }
    }

    /**
     * Отскок касаний (solveRestitution): одним блоком, волнами (rs_solve). Нитей 256: на 1024 ядру (тело касания, деление
     * массы кости, поиск в таблице) не хватает регистров SM — CUDA_ERROR_LAUNCH_OUT_OF_RESOURCES. Затем, если в позиционном
     * проходе были упоры, отскок толкнувших упоров (fixedRestitution, кусок 5к) — тоже одним блоком.
     */
    fun restitution() {
        val x = ce ?: return
        if (ctM == 0 || x.restitution <= 0.0f) return
        MemoryStack.stackPush().use { stack -> cu.launch(rsSolveKernel, 1, RS_THREADS, 0, KernelArgs(stack, 0).done()) }
        boneWarps(rsBonesKernel, ctNb)
        if (fixedCount > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(fxRestitutionKernel, 1, RS_THREADS, 0, KernelArgs(stack, 0).done())
        }
    }

    // --- цепочка тика (кусок 7): стадия касаний подшага целиком на карте, хост ничего не читает ---

    private val ctSetDirKernel = cu.function(module, "ct_set_dir")
    private val ctStartDeepFlagsKernel = cu.function(module, "ct_start_deep_flags")
    private val pcBoundsMoversKernel = cu.function(module, "pc_bounds_movers")
    private val ctEventsKernel = cu.function(module, "ct_events")
    private val ctPressureClearKernel = cu.function(module, "ct_pressure_clear")
    private val plasticLinksKernel = cu.function(module, "plastic_links")
    private val plasticTrisKernel = cu.function(module, "plastic_tris")
    private var chainBackwards = false

    private fun one(kernel: Long, threads: Int) =
        MemoryStack.stackPush().use { stack -> cu.launch(kernel, 1, threads, 0, KernelArgs(stack, 0).done()) }

    /** Начало цепочки (касания залиты [contactUpload] с chain): направление обхода касаний — как у Kotlin до переключения. */
    fun chainStart() { chainBackwards = ce?.backwards ?: false }

    /** Направление обхода касаний цепочки — сухой прогон тика (CudaTick.dryHash) возвращает его как было. */
    internal var chainDirection: Boolean
        get() = chainBackwards
        set(v) { chainBackwards = v }

    /** Начало тика цепочки: давление касаний тика с нуля (solveTick). */
    fun chainTickBegin() { if (ce != null) run(ctPressureClearKernel, e.n) }

    /**
     * Стадия касаний подшага в цепочке (prepareContactStage + solveContacts): широкая фаза — если [update] (чётный подшаг;
     * [full] и [staticRebuild] — как решил бы Kotlin), CCD, поиск пробоя (границы — при обновлении пар), сборка, учёт
     * импульса, направление обхода, массы костей, решение, упоры, события (гибель, пробой — флаг 512). Запуски — на место
     * касаний, счётчики — на карте.
     */
    fun chainContacts(update: Boolean, full: Boolean, staticRebuild: Boolean) {
        chainPairs(update, full, staticRebuild)
        chainPrepare(update)
        chainSolve()
    }

    /** Часть стадии касаний цепочки: обновление списка пар (если [update]). */
    fun chainPairs(update: Boolean, full: Boolean, staticRebuild: Boolean) {
        if (ce == null || cb == null) return
        if (update) broadphase.updateResident(full, staticRebuild)
    }

    /**
     * Часть стадии касаний цепочки: CCD, поиск пробоя ([update] — пересчёт границ), сборка списка, удар по спящему, учёт
     * импульса. Вариант Б (кусок 3): удар по спящему подшага [step] останавливает тик сразу после проверки (halt_wake); повтор
     * подготовки после пробуждения ([wakeCheck] = false) удара не проверяет — как второй prepare у Kotlin.
     */
    fun chainPrepare(update: Boolean, step: Int = 0, wakeCheck: Boolean = true) {
        val b = cb ?: return
        if (ce == null) return
        val cap = ctCap; val nb = ctNb
        run(ccdResetKernel, maxOf(b.verts.size, nb))
        runEach(ccdPairsKernel, cap)
        ccdList()
        ccdFinish()
        if (b.pierceOn) {
            if (update) run(pcBoundsMoversKernel, b.verts.size)
            runEach(pcCountKernel, cap); scanMulti(2, 0, cap); runEach(pcWriteKernel, cap); one(pcListKernel, 1)
        }
        runEach(cbFlagsKernel, cap); scanMulti(1, 0, cap); runEach(cbWriteKernel, cap)
        val sw = sleepWake
        if (sw != null && sw.on && wakeCheck) {
            MemoryStack.stackPush().use { stack ->
                cu.launch(ctSleepWakeKernel, minOf((cap + PARTICLE_THREADS - 1) / PARTICLE_THREADS, GRID_CAP), PARTICLE_THREADS, 0,
                    KernelArgs(stack, 3).ptr(dSleepBits).float(sw.wake2).float(sw.ground2).done())
            }
            if (eventsOn) MemoryStack.stackPush().use { stack ->
                cu.launch(haltWakeKernel, 1, 1, 0, KernelArgs(stack, 1).int(step).done())
            }
        }
        if (e.cancelSpinOn) runEach(momNoteKernel, cap)
    }

    private val haltWakeKernel = cu.function(module, "halt_wake")

    private val ctSleepWakeKernel = cu.function(module, "ct_sleep_wake")
    private var sleepWake: SleepWakeExport? = null
    private var dSleepBits = 0L

    /**
     * Сон для цепочки (с заливкой мира): признаки по частице для проверки «удар будит спящего» (ct_sleep_wake, флаг 2048 —
     * тик отдаётся Kotlin). Без спящих проверки нет.
     */
    fun sleepUpload(s: SleepWakeExport, patch: RefreshRanges? = null) {
        sleepPool.begin()
        sleepPool.grownFrom = grownFrom
        sleepWake = s
        dSleepBits = if (s.on) sleepPool.constBytesRuns(s.bits, patch?.particles) else 0L
        sleepPool.flush()
    }

    /**
     * Метки неуязвимости делящихся и мягкий старт касаний новорождённых — на карту перед тиком: их каждый тик пишет
     * дорастание (easeNewborn), а у карты они с заливки. [ramp] — BodyState.contactRamp (длина — число частиц).
     */
    fun writeGrowth(immune: ByteArray, ramp: FloatArray) {
        // В копию входа тика (кусок 27), как writeMotion.
        if (ce != null && dCtImmune != 0L) uploadStage.bytes(dCtImmune, immune, 0, e.n)
        if (dContactRamp != 0L && ramp.size >= e.n && e.contactRamp.size >= e.n) uploadStage.floats(dContactRamp, ramp, 0, e.n)
    }

    /** Часть стадии касаний цепочки: направление обхода, массы костей, решение, упоры, события. */
    fun chainSolve() {
        val x = ce ?: return
        val b = cb ?: return
        val cap = ctCap; val n = e.n; val nb = ctNb
        if (x.sweepFlip) chainBackwards = !chainBackwards
        MemoryStack.stackPush().use { stack -> cu.launch(ctSetDirKernel, 1, 1, 0, KernelArgs(stack, 1).int(chainBackwards.i()).done()) }
        run(ctClearKernel, n)
        if (x.bonesOn && nb > 0) { boneWarps(ctBonesKernel, nb); one(ctBtClearKernel, 1024); runEach(ctBtCountKernel, cap) }
        if (x.killOn) run(ctStartDeepFlagsKernel, b.verts.size)
        runEach(ctSolveKernel, cap)
        passForces(cap, n, nb, x.bonesOn, 0)
        if (fixedPossible) {
            one(fxListKernel, 1024)
            for (sweep in 0 until FIXED_SWEEPS) {
                runEach(fxSweepClearKernel, maxOf(n, cap))
                runEach(fxZKernel, cap, 0); runEach(fxZKernel, cap, 1); runEach(fxSolveKernel, cap, sweep)
                passForces(cap, n, nb, x.bonesOn, 1)
            }
        }
        run(ctEventsKernel, n)
    }

    /**
     * В залитом мире есть неподвижные частицы (обратная масса ≤ 0): упоры (contactKind → KIND_FIXED) бывают только с ними.
     * Без них проходы упоров пустые (fx_list находит ноль, ядра проходов выходят сразу, отскок упоров ничего не делает), а в
     * графе тика это ~55 узлов на подшаг из ~110: тик карты −9% у мира 8 существ (13.3 → 12.1 мс), −4…5% у 64 и 256 (пустой
     * узел графа стоит около микросекунды; замер 28.11, часть 12). Обратную массу на
     * карте пишет только заливка (ядра её лишь читают; гибель посреди тика — событие, и подшаги с него карта отбрасывает),
     * так что признак верен до следующей заливки, а граф после заливки записывается заново. После заливки — по всем
     * частицам; цепочка уточняет его по вершинам контура ([limitFixedTo]).
     */
    private var fixedPossible = true

    /**
     * Упоры — только если неподвижна какая-то из вершин контура [verts] (BoundaryContacts.verts): касания строятся из пар
     * широкой фазы, а пары — из этих вершин. Неподвижные частицы вне контура (пустые слоты свободных частиц у мира стенда —
     * 256 штук с обратной массой 0) упором не станут. Вершины контура между заливками те же (смена контура — заливка).
     */
    fun limitFixedTo(verts: IntArray) {
        var any = false
        for (v in verts) if (v in 0 until e.n && e.invMass[v] <= 0.0f) { any = true; break }
        fixedPossible = any
    }

    /**
     * Посреди тика (вариант Б): признак упоров — прежний, и его ставит неподвижная вершина контура среди задетых частиц
     * [dirty] (гибель посреди тика — обратная масса 0; вершины контура вне задетых учёт не меняет). Признак, оставшийся от
     * вершины, которая ушла из контура, даёт лишь холостые проходы упоров до следующей заливки между тиками; проход же по всем
     * вершинам ([limitFixedTo]) у миллиона стоил около миллисекунды на остановку. Проверка «по всем задетым» без признака
     * вершины ставила его погибшим клеткам (из касаний они уже вышли) — досчёт с холостыми проходами упоров дорожал на
     * 1.2–1.5 мс на остановку (замер 30.11).
     */
    fun noteFixedAmong(dirty: IndexRuns, invMass: FloatArray, contacts: io.github.some_example_name.physics.BoundaryContacts) {
        if (fixedPossible) return
        dirty.forEach { a, b ->
            for (i in a until minOf(b, e.n, invMass.size)) if (invMass[i] <= 0.0f && contacts.isContourVertex(i)) { fixedPossible = true; return@forEach }
        }
    }

    /** Число касаний цепочки на карте (итог сборки) — для разбора; заодно его видят [contactList] и [contactResult]. */
    fun chainContactCount(): Int { val a = IntArray(1); cu.readInts(dCbCount, a); ctM = a[0]; return a[0] }

    /** Частицы касаний для быстрого прохода скоростей в цепочке (markVelocityTouched): на место касаний. */
    fun chainMarkTouched() {
        if (ce == null) return
        runEach(rsTouchedKernel, ctCap)
        if (ctNb > 0) run(rsTouchedBonesKernel, ctNb, ORG_THREADS)
    }

    /** Отскок касаний и упоров в цепочке: без касаний ядра ничего не делают (их число на карте). */
    fun chainRestitution() {
        val x = ce ?: return
        if (x.restitution <= 0.0f) return
        one(rsSolveKernel, RS_THREADS)
        boneWarps(rsBonesKernel, ctNb)
        if (fixedPossible) one(fxRestitutionKernel, RS_THREADS)
    }

    private var plastic: PlasticExport? = null
    private var dConGone = 0L; private var dConHold = 0L; private var dTriHold = 0L

    /** Пластичность тика (applyPlasticity): мёртвые рёбра и выдержки — на карту; дальше выдержки живут там. */
    fun plasticUpload(p: PlasticExport, patch: RefreshRanges? = null, resync: Boolean = false) {
        plasticPool.begin()
        plasticPool.grownFrom = grownFrom
        plasticPool.midTick = midTick
        plastic = p
        // Мёртвые рёбра ядра только читают — сверкой (кусок 26); выдержки пишут — целиком (после тика Kotlin, [resync], —
        // тоже: их посчитал он).
        dConGone = plasticPool.constBytesRuns(p.conGone, patch?.links)
        dTriOff = plasticPool.constBytesRuns(p.triOff, patch?.triangles)
        dConHold = plasticPool.bytesRuns(p.conHold, if (resync) null else patch?.links)
        dTriHold = plasticPool.bytesRuns(p.triHold, if (resync) null else patch?.triangles)
        plasticPool.flush()
        plasticPool.midTick = false
    }

    private var dTriOff = 0L

    /** Пластичность раз в тик после подшагов: связи, затем треугольники (каждый сам по себе). */
    fun plasticity() {
        val p = plastic ?: return
        if (!p.on) return
        val links = p.conGone.size; val tris = p.triHold.size
        if (links > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(plasticLinksKernel, (links + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0,
                KernelArgs(stack, 6).ptr(dConGone).ptr(dConHold).int(links).float(p.k).float(p.yieldStrain).int(p.holdMax).done())
        }
        if (tris > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(plasticTrisKernel, (tris + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0,
                KernelArgs(stack, 6).ptr(dTriOff).ptr(dTriHold).int(tris).float(p.k).float(p.yieldStrain).int(p.holdMax).done())
        }
    }

    /** Выдержки пластичности на карте: связей и треугольников. */
    fun plasticHolds(): Pair<ByteArray, ByteArray> {
        val p = plastic ?: return ByteArray(0) to ByteArray(0)
        return readBytes(dConHold, p.conGone.size) to readBytes(dTriHold, p.triHold.size)
    }

    /** Итог прохода касаний на карте: поля касаний, массы и центры костей, заявки на гибель, давление. */
    class ContactResult(val nx: FloatArray, val ny: FloatArray, val lam: FloatArray, val lamTot: FloatArray, val lamInit: FloatArray,
                        val kind: ByteArray, val boneM: FloatArray, val boneCx: FloatArray, val boneCy: FloatArray,
                        val boneI: FloatArray, val kills: IntArray, val pressure: FloatArray, val pressureN: IntArray)

    fun contactResult(): ContactResult {
        val x = ce!!
        val m = ctM; val nb = ctNb; val n = e.n
        fun floats(ptr: Long, size: Int) = FloatArray(size).also { if (size > 0) cu.readFloats(ptr, it, size) }
        val kill = readBytes(dCtKill, n)
        return ContactResult(floats(dCtNx, m), floats(dCtNy, m), floats(dCtLam, m), floats(dCtLamTot, m), floats(dCtLamInit, m),
            readBytes(dCtKind, m), floats(dCtBoneM, nb), floats(dCtBoneCx, nb), floats(dCtBoneCy, nb), floats(dCtBoneI, nb),
            (0 until n).filter { kill[it].toInt() != 0 }.toIntArray(),
            if (x.pressureOn) floats(dCtPressure, n) else FloatArray(0),
            if (x.pressureOn) IntArray(n).also { cu.readInts(dCtPressureN, it, n) } else IntArray(0))
    }

    /** StrictMath sin и cos (fdlibm) на карте для углов [angles] (|x| ≤ π/4): по паре на угол. */
    fun fdlibmProbe(angles: DoubleArray): DoubleArray {
        val inp = cu.uploadDoubles(angles); val out = cu.alloc(16L * angles.size)
        try {
            MemoryStack.stackPush().use { stack ->
                cu.launch(fdlibmProbeKernel, (angles.size + 255) / 256, 256, 0,
                    KernelArgs(stack, 3).ptr(inp).ptr(out).int(angles.size).done())
            }
            return DoubleArray(2 * angles.size).also { cu.readDoubles(out, it) }
        } finally { cu.free(inp); cu.free(out) }
    }

    /** Множители и длины, которые ведёт вход тика: длина покоя связей, множитель клетки связей и треугольников, площадь покоя. */
    fun readConRest(out: FloatArray) = cu.readFloats(dConRest, out, e.conRest.size)
    fun readConCellScale(out: FloatArray) = cu.readFloats(dConCellScale, out, e.conCellScale.size)
    fun readTriCellScale(out: FloatArray) = cu.readFloats(dTriCellScale, out, e.triCellScale.size)
    fun readTriRest2(out: FloatArray) = cu.readFloats(dTriRest2, out, e.triRest2.size)
    fun readMuscleScale(out: FloatArray) { if (e.muscleScaleOf.isNotEmpty()) cu.readFloats(dMuscleScale, out, e.muscleScaleOf.size) }
    fun readGrowTarget(out: FloatArray) { if (e.conGrowTarget.isNotEmpty()) cu.readFloats(dGrowTarget, out, e.conGrowTarget.size) }

    /** Давление касаний тика в массивы мира (его читает лопание в конце тика); false — на карте оно не копится. */
    fun readPressure(pressure: FloatArray, pressureN: IntArray?): Boolean {
        val x = ce ?: return false
        if (!x.pressureOn) return false
        cu.readFloats(dCtPressure, pressure, e.n)
        if (pressureN != null && x.pressureN.isNotEmpty()) cu.readInts(dCtPressureN, pressureN, e.n)
        return true
    }

    /**
     * Положения, прошлые положения и скорости — на карту, в залитый мир того же состава: между тиками их меняет процессор
     * (скорость жгутика, перестановка, рамка мира после шага).
     */
    fun writeMotion(px: FloatArray, py: FloatArray, prevX: FloatArray, prevY: FloatArray, vx: FloatArray, vy: FloatArray) {
        // В копию входа тика (кусок 27): на карте — после tickInput (он сливает копию до запусков тика).
        val n = e.n
        uploadStage.floats(dPx, px, 0, n); uploadStage.floats(dPy, py, 0, n)
        uploadStage.floats(dPrevX, prevX, 0, n); uploadStage.floats(dPrevY, prevY, 0, n)
        uploadStage.floats(dVx, vx, 0, n); uploadStage.floats(dVy, vy, 0, n)
    }

    /** Число частиц залитого мира. */
    val particleCount: Int get() = e.n

    private val errAtKernel = cu.function(module, "err_at")
    private var dErrAt = 0L

    /** Флаги после подшага [step] — в errAt[step] (цепочка тика зовёт после каждого подшага). */
    fun markErrAt(step: Int) = MemoryStack.stackPush().use { stack ->
        cu.launch(errAtKernel, 1, 1, 0, KernelArgs(stack, 2).ptr(dErrAt).int(step).done())
    }

    /** Подшаг, в котором появились флаги карты (первый с флагами), или -1. */
    fun firstErrStep(): Int {
        val a = IntArray(SUBSTEPS)
        cu.readInts(dErrAt, a)
        return a.indexOfFirst { it != 0 }
    }

    /**
     * «Серия покоя ещё не началась» по организму (calmTicks == 0) — на карту перед тиком: счёт покоя ведёт процессор
     * (updateSleep в конце тика), а место начала серии карта ставит сама (removeTickJitter).
     */
    fun writeCalmZero(calmTicks: IntArray) {
        val m = e.drag.organismCount
        if (!e.drag.calmOn || m == 0) return
        if (calmZero.size < m) calmZero = ByteArray(maxOf(m, 2 * calmZero.size))
        for (o in 0 until m) calmZero[o] = if (calmTicks[o] == 0) 1 else 0
        uploadStage.bytes(dCalmZero, calmZero, 0, m) // в копию входа тика (кусок 27), как writeMotion
    }

    private var calmZero = ByteArray(0)

    /** DeviceWorld: указатели по 8 байт, затем int и float по 4 — тот же порядок, что в substep.cu; проверка — world_probe. */
    private fun writeWorld(pointers: List<Long>) {
        val ints = intArrayOf(
            e.n, e.blockCount, e.seam, e.bucketCount,
            e.linkKind, e.conFiberC2.size, e.conGrowTarget.size, e.triFiberById.size, areaFlags(),
            e.cellScalesOn.i(), e.fibersOn.i(), e.areasOn.i(), e.bendOn.i(), e.rampOn.i(), e.bonesRigid.i(),
            e.tearingOn.i(), e.membranePassTear.i(), e.boundsOn.i(), e.cancelSpinOn.i(), e.maxlenEarly.i(),
            e.vel.gripOn.i(), e.vel.clampOn.i(), e.vel.mediumOn.i(), e.vel.gravityOn.i(),
            e.drag.organismCount, e.drag.pairOrg.size, e.drag.dragOn.i(), e.drag.flowOn.i(), e.drag.calmOn.i(),
            e.momentum.chunkFrom.size,
            e.orient.bonesOn.i(),
        )
        val floats = floatArrayOf(
            e.h, e.linkAlpha, e.fiberK, e.areaAlpha, e.areaAlphaInverted, e.areaMaxStep, SubstepExport.AREA_PULL_CAP,
            e.bendAlpha, e.flapAlpha, e.boneCap,
            SubstepExport.MUSCLE_MAX_PULL_VALUE, SubstepExport.LINK_MAX_STRETCH_VALUE, SubstepExport.RELAXED_STRETCH_DELTA,
            SubstepExport.CRUSH_RATIO, SubstepExport.NEAR_HI2, SubstepExport.NEAR_LO2, e.tear, e.tendonTear, e.membraneTear, e.sealMinR2,
            e.linkStep, SubstepExport.GRAVITY_VALUE, SubstepExport.GROUND_Y_VALUE, SubstepExport.GROUND_FRICTION_VALUE,
            e.minX, e.maxX, e.minY, e.maxY,
            e.vel.invH, e.vel.maxV, e.vel.maxV2, e.vel.gravityDv, e.vel.keep, e.vel.dragHTick, e.vel.viscK,
            SubstepExport.GROUND_RESTITUTION_VALUE,
            e.drag.invDt, e.drag.hTick, e.drag.kf, e.drag.kd, e.drag.flowMass, e.drag.normalDrag, e.drag.normalDragQ,
            e.drag.tangentDrag,
        )
        val size = (8L * pointers.size + 4L * (ints.size + floats.size) + 7) / 8 * 8
        check(size == worldBytes) { "DeviceWorld: на карте $worldBytes байт, а у хоста $size — поля разошлись с substep.cu" }
        val buf = MemoryUtil.memCalloc(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        try {
            for (ptr in pointers) buf.putLong(ptr)
            for (v in ints) buf.putInt(v)
            for (v in floats) buf.putFloat(v)
            buf.flip()
            cu.upload(worldAddress, buf, size)
        } finally { MemoryUtil.memFree(buf) }
        // Раскладка от заливки к заливке не меняется: проверки на первой хватает (проба ждёт карту).
        if (!worldProbed) { probeOf(probeKernel, pointers, ints, floats, worldBytes, "DeviceWorld"); worldProbed = true }
    }

    private var worldProbed = false

    /**
     * Концы каждой группы полей структуры в памяти констант так, как их читает карта (ядро [kernel]): разойдись порядок —
     * расхождение видно сразу, а не по битам.
     */
    private fun probeOf(kernel: Long, pointers: List<Long>, ints: IntArray, floats: FloatArray, bytes: Long, name: String) {
        val out = cu.alloc(8L * 7)
        try {
            MemoryStack.stackPush().use { stack -> cu.launch(kernel, 1, 1, 0, KernelArgs(stack, 1).ptr(out).done()) }
            val got = IntArray(14)
            cu.readInts(out, got)
            fun long(k: Int) = (got[2 * k].toLong() and 0xFFFFFFFFL) or (got[2 * k + 1].toLong() shl 32)
            val want = longArrayOf(pointers.first(), pointers.last(), ints.first().toLong(), ints.last().toLong(),
                floats.first().toRawBits().toLong(), floats.last().toRawBits().toLong(), bytes)
            for (k in want.indices) check(long(k) == want[k]) { "$name: поле $k на карте ${long(k)}, у хоста ${want[k]}" }
        } finally { cu.free(out) }
    }

    private fun areaFlags(): Int =
        (if (e.cellScalesOn) 1 else 0) or (if (e.softnessOn) 2 else 0) or (if (e.fibersOn) 4 else 0)

    private fun Boolean.i() = if (this) 1 else 0

    /** Одна стадия (SubstepExport.STAGE_*) по всем блокам ([seams] = false) или по всем наборам швов. */
    fun stage(which: Int, backwards: Boolean, seams: Boolean) = MemoryStack.stackPush().use { stack ->
        val grid = if (seams) e.bucketCount - e.seam else e.blockCount
        if (grid <= 0) return@use
        cu.launch(stageKernel, grid, threads, 0,
            KernelArgs(stack, 3).int(which).int(backwards.i()).int(seams.i()).done())
    }

    /**
     * Обход блоков подшага: блоки (интегрирование и все стадии), швы, общий предел — блоки, затем швы. С липучками ([joints])
     * — как solveSubsteps: общий предел внутри обхода, только если у раскладки есть швы, затем липучки, затем общий предел.
     */
    fun iteration(backwards: Boolean, slow: Boolean) {
        blockPass(backwards, slow)
        seamPass(backwards, slow)
        if (jointN == 0) { globalLimit(backwards); return }
        if (jointSeams) globalLimit(backwards)
        MemoryStack.stackPush().use { stack -> cu.launch(jointSolveKernel, 1, 1, 0, KernelArgs(stack, 0).done()) }
        globalLimit(backwards)
    }

    private fun globalLimit(backwards: Boolean) {
        stage(SubstepExport.STAGE_LIMITS_GLOBAL, backwards, seams = false)
        stage(SubstepExport.STAGE_LIMITS_GLOBAL, backwards, seams = true)
    }

    // --- липучки (кусок 6) ---

    private val jointArrays = ReusedDeviceArrays(cu, JOINT_ARRAYS, uploadStage)
    private var jointN = 0
    private var jointSeams = false
    private var jointSlot = IntArray(0)
    private var dJointLive = 0L; private var dJointTorn = 0L; private var dJointState = 0L
    private var jointProbed = false

    /**
     * Липучки тика (после входов тика у Kotlin — там prepareJoints собирает активные): концы, длина покоя, податливость,
     * жива ли — в порядке активных; порог разрыва. Звать после заливки мира ([upload] их сбрасывает).
     */
    fun joints(x: JointsExport) {
        jointN = x.a.size; jointSeams = x.seamsLimit; jointSlot = x.slot
        val p = ArrayList<Long>(JOINT_ARRAYS)
        fun i(a: IntArray) = jointArrays.ints(p.size, a).also { p.add(it) }
        fun f(a: FloatArray) = jointArrays.floats(p.size, a).also { p.add(it) }
        fun b(a: ByteArray) = jointArrays.bytes(p.size, a).also { p.add(it) }
        // Порядок — как поля JointWorld в substep.cu.
        i(x.a); i(x.b); f(x.rest); f(x.compliance); dJointLive = b(x.live)
        dJointTorn = i(IntArray(maxOf(1, jointN))); dJointState = i(IntArray(1))
        uploadStage.flush()
        writeConst(jointAddress, jointBytes, p, intArrayOf(jointN), floatArrayOf(x.tear), if (jointProbed) null else jointProbeKernel, "JointWorld")
        jointProbed = true
    }

    /** Липучек нет (их массивы карты остаются под следующие — место только растёт). */
    private fun clearJoints() { jointN = 0 }

    /** Порванные липучки с их заливки ([joints]) — слоты в порядке разрыва (так Kotlin освобождает их, freeJoint). */
    fun jointTorn(): IntArray {
        if (jointN == 0) return IntArray(0)
        val c = IntArray(1); cu.readInts(dJointState, c)
        val q = IntArray(c[0]); if (c[0] > 0) cu.readInts(dJointTorn, q, c[0])
        return IntArray(q.size) { jointSlot[q[it]] }
    }

    /** Живы ли липучки (в порядке активных) и их слоты. */
    fun jointLive(): Pair<ByteArray, IntArray> = readBytes(dJointLive, jointN) to jointSlot

    /** Структура в памяти констант: указатели по 8 байт, затем int и float по 4 — как в substep.cu; [probe] — проверка раскладки. */
    private fun writeConst(address: Long, bytes: Long, pointers: List<Long>, ints: IntArray, floats: FloatArray, probe: Long?, name: String) {
        val size = (8L * pointers.size + 4L * (ints.size + floats.size) + 7) / 8 * 8
        check(size == bytes) { "$name: на карте $bytes байт, а у хоста $size — поля разошлись с substep.cu" }
        val buf = MemoryUtil.memCalloc(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        try {
            for (ptr in pointers) buf.putLong(ptr)
            for (v in ints) buf.putInt(v)
            for (v in floats) buf.putFloat(v)
            buf.flip()
            cu.upload(address, buf, size)
        } finally { MemoryUtil.memFree(buf) }
        if (probe != null) probeOf(probe, pointers, ints, floats, bytes, name)
    }

    /** Блоки: интегрирование и все стадии одним запуском. */
    fun blockPass(backwards: Boolean, slow: Boolean) = MemoryStack.stackPush().use { stack ->
        cu.launch(blockKernel, e.blockCount, threads, 0, KernelArgs(stack, 3).int(backwards.i()).int(slow.i()).int(1).done())
    }

    /** Наборы швов: все стадии одним запуском. */
    fun seamPass(backwards: Boolean, slow: Boolean) {
        if (e.bucketCount <= e.seam) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(seamKernel, e.bucketCount - e.seam, threads, 0, KernelArgs(stack, 2).int(backwards.i()).int(slow.i()).done())
        }
    }

    /** Начало скоростей подшага (velocity_begin): восстановление с хваткой и гравитацией, или быстрый проход ([fast]). */
    fun velocityBegin(fast: Boolean) = perParticle(velBeginKernel, fast.i())

    /**
     * Конец скоростей подшага (velocity_end): проход после редких стадий; [last] — последний подшаг (среда). [onlyTouched] —
     * после быстрого прохода: только частицы касаний (finishVelocityTouched).
     */
    fun velocityEnd(last: Boolean, onlyTouched: Boolean = false) = MemoryStack.stackPush().use { stack ->
        cu.launch(velEndKernel, (e.n + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0,
            KernelArgs(stack, 2).int(last.i()).int(onlyTouched.i()).done())
    }

    /** Вязкость последнего подшага: блоки, затем швы. */
    fun viscosity() {
        MemoryStack.stackPush().use { stack -> cu.launch(viscKernel, e.blockCount, threads, 0, KernelArgs(stack, 1).int(0).done()) }
        if (e.bucketCount > e.seam) MemoryStack.stackPush().use { stack ->
            cu.launch(viscKernel, e.bucketCount - e.seam, threads, 0, KernelArgs(stack, 1).int(1).done())
        }
    }

    private fun perParticle(kernel: Long, arg: Int) = MemoryStack.stackPush().use { stack ->
        cu.launch(kernel, (e.n + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 1).int(arg).done())
    }

    /** Начало тика (beginTickMotion): положения бодрствующих частиц — для средней скорости за тик. */
    fun tickBegin() = perParticle(dragParticleKernel, DRAG_TICK_BEGIN)

    /**
     * Сопротивление среды последнего подшага (после вязкости), как removeTickJitter + applyNormalDrag + restoreTickJitter:
     * пары «кусок × организм» (дрожь в сторону, удаление от места покоя, суммы импульса в double), организмы (суммы во
     * float по порядку кусков, шаг запаса среды), блоки (плата частиц и рёбра контура), рёбра швов, дрожь обратно.
     */
    fun normalDrag() { for ((_, part) in normalDragParts) part() }

    /** Запуски сопротивления среды по порядку — для замера по частям. */
    val normalDragParts: List<Pair<String, () -> Unit>> = listOf(
        "пары" to {
            val pairs = e.drag.pairOrg.size
            if (pairs > 0) MemoryStack.stackPush().use { stack -> cu.launch(dragPairsKernel, pairs, PAIR_BLOCK, 0, KernelArgs(stack, 0).done()) }
        },
        "организмы" to {
            val orgs = e.drag.organismCount
            if (orgs > 0) MemoryStack.stackPush().use { stack ->
                cu.launch(dragFlowKernel, (orgs + ORG_THREADS - 1) / ORG_THREADS, ORG_THREADS, 0, KernelArgs(stack, 0).done())
            }
        },
        "плата и рёбра блоков" to {
            MemoryStack.stackPush().use { stack -> cu.launch(dragBlocksKernel, e.blockCount, threads, 0, KernelArgs(stack, 0).done()) }
        },
        "рёбра швов" to {
            if (e.bucketCount > e.seam) MemoryStack.stackPush().use { stack ->
                cu.launch(dragSeamsKernel, e.bucketCount - e.seam, threads, 0, KernelArgs(stack, 0).done())
            }
        },
        "дрожь обратно" to { perParticle(dragParticleKernel, DRAG_RESTORE) },
    )

    /**
     * Касания подшага (после обхода блоков): пока на карте из них — только ориентация контура (кусок 5а), и только если у
     * выгрузки стадия касаний идёт. Самих касаний карта ещё не решает: сверка следит, чтобы у Kotlin их не было.
     */
    fun contactStage() { if (e.orient.on) orientStage() }

    /** Ориентация контура (solveBoundaryOrientationStage): блоки, затем швы. */
    fun orientStage() {
        MemoryStack.stackPush().use { stack -> cu.launch(orientBlocksKernel, e.blockCount, threads, 0, KernelArgs(stack, 0).done()) }
        if (e.bucketCount > e.seam) MemoryStack.stackPush().use { stack ->
            cu.launch(orientSeamsKernel, e.bucketCount - e.seam, threads, 0, KernelArgs(stack, 0).done())
        }
    }

    /** Сколько вывернутых треугольников нашла ориентация контура с заливки. */
    fun orientHits(): Int { val a = IntArray(1); cu.readInts(dOrientHits, a); return a[0] }

    /**
     * Начало учёта импульса за тик (после tickBegin): корни групп организмов, группы и цели частиц; живые липучки сливают
     * группы своих концов, как касание (noteJointsMomentum).
     */
    fun momentumBegin() {
        if (!e.cancelSpinOn) return
        perOrganism(momFirstKernel, null)
        perParticle0(momBeginKernel)
        if (jointN > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(jointNoteKernel, (jointN + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
    }

    /**
     * Касания подшага в учёте импульса (noteContacts, кусок 5д): слияние групп и удержание касанием неподвижной частицы.
     * Касания — залитые [contactUpload]; у Kotlin это сразу после подготовки пар, до решения касаний.
     */
    fun momentumNote() {
        if (!e.cancelSpinOn || ctM == 0) return
        MemoryStack.stackPush().use { stack ->
            cu.launch(momNoteKernel, (ctM + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
        }
    }

    /** Снятие импульса в конце тика (после velocityEnd последнего подшага) и потолок скорости. */
    fun momentumCancel() { if (e.cancelSpinOn) for ((_, part) in momentumCancelParts) part() }

    /** Запуски снятия импульса по порядку — для замера по частям. */
    val momentumCancelParts: List<Pair<String, () -> Unit>> = listOf(
        "корни и суммы импульса" to { momChunks(0) },
        "центры групп" to { perParticle1(momMergeKernel, 0) },
        "суммы инерции" to { momChunks(1) },
        "вращение групп" to { perParticle1(momMergeKernel, 1) },
        "поправка и потолок" to { perParticle0(momApplyKernel) },
    )

    private fun momChunks(phase: Int) {
        val chunks = e.momentum.chunkFrom.size
        if (chunks > 0) MemoryStack.stackPush().use { stack ->
            cu.launch(momChunksKernel, chunks, MOM_THREADS, 0, KernelArgs(stack, 1).int(phase).done())
        }
    }

    private fun perParticle1(kernel: Long, arg: Int) = MemoryStack.stackPush().use { stack ->
        cu.launch(kernel, (e.n + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 1).int(arg).done())
    }

    /** Нить на организм; [arg] — единственный аргумент ядра или null, если аргументов нет. */
    private fun perOrganism(kernel: Long, arg: Int?) {
        val orgs = e.drag.organismCount
        if (orgs == 0) return
        MemoryStack.stackPush().use { stack ->
            val args = if (arg == null) KernelArgs(stack, 0) else KernelArgs(stack, 1).int(arg)
            cu.launch(kernel, (orgs + ORG_THREADS - 1) / ORG_THREADS, ORG_THREADS, 0, args.done())
        }
    }

    private fun perParticle0(kernel: Long) = MemoryStack.stackPush().use { stack ->
        cu.launch(kernel, (e.n + PARTICLE_THREADS - 1) / PARTICLE_THREADS, PARTICLE_THREADS, 0, KernelArgs(stack, 0).done())
    }

    /** Корни групп учёта импульса на карте. */
    fun readParent(out: IntArray) = cu.readInts(dParent, out, e.n)

    /** Сопротивление среды на карте: по частице — дрожь тика и место покоя, по организму — удаление, запас, суммы. */
    fun readDrag(jitterX: FloatArray, jitterY: FloatArray, anchorX: FloatArray, anchorY: FloatArray, drift2: FloatArray,
                 flowVX: FloatArray, flowVY: FloatArray, comAccX: FloatArray, comAccY: FloatArray) {
        cu.readFloats(dJitterX, jitterX, e.n); cu.readFloats(dJitterY, jitterY, e.n)
        cu.readFloats(dAnchorX, anchorX, e.n); cu.readFloats(dAnchorY, anchorY, e.n)
        val m = e.drag.organismCount
        if (m == 0) return
        cu.readFloats(dOrgDrift2, drift2, m); cu.readFloats(dFlowVX, flowVX, m); cu.readFloats(dFlowVY, flowVY, m)
        cu.readFloats(dComAccX, comAccX, m); cu.readFloats(dComAccY, comAccY, m)
    }

    fun readVelocities(vx: FloatArray, vy: FloatArray) { cu.readFloats(dVx, vx, e.n); cu.readFloats(dVy, vy, e.n) }

    /** Положения и скорости на карте по отрезкам частиц [runs] — в те же места массивов JVM (вариант Б: тела событий). */
    fun readMotionRuns(runs: IndexRuns, px: FloatArray, py: FloatArray, vx: FloatArray, vy: FloatArray) {
        runs.forEach { a, b ->
            val c = minOf(b, e.n) - a
            if (c > 0) {
                cu.readFloatsAt(dPx + 4L * a, px, a, c); cu.readFloatsAt(dPy + 4L * a, py, a, c)
                cu.readFloatsAt(dVx + 4L * a, vx, a, c); cu.readFloatsAt(dVy + 4L * a, vy, a, c)
            }
        }
    }

    /** Запас среды организмов на карте (после среды последнего подшага — уже нового тика). */
    fun readFlows(flowVX: FloatArray, flowVY: FloatArray) {
        val m = e.drag.organismCount
        if (m > 0) { cu.readFloats(dFlowVX, flowVX, m); cu.readFloats(dFlowVY, flowVY, m) }
    }

    /** Учёт импульса за тик на карте: снимок скоростей и накопленный внешний импульс. */
    fun readMomentum(beforeX: FloatArray, beforeY: FloatArray, targetX: DoubleArray, targetY: DoubleArray, targetL: DoubleArray) {
        cu.readFloats(dBeforeX, beforeX, e.n); cu.readFloats(dBeforeY, beforeY, e.n)
        cu.readDoubles(dTargetX, targetX, e.n); cu.readDoubles(dTargetY, targetY, e.n); cu.readDoubles(dTargetL, targetL, e.n)
    }

    /** Упоров в потолок скорости с заливки и наибольший квадрат скорости (биты float). */
    fun speedStats(): Pair<Int, Float> {
        val a = IntArray(1); val b = IntArray(1); cu.readInts(dSpeedCaps, a); cu.readInts(dPeak, b)
        return a[0] to Float.fromBits(b[0])
    }

    // --- итог тика одним копированием (кусок 16) ---

    private val copyKernel = cu.function(module, "copy_segments")
    private var segDev = LongArray(32); private var segBytes = LongArray(32); private var segOff = LongArray(32)
    private var segHost = LongArray(32)
    private var segN = 0
    private var gatherDesc = 0L; private var gatherDescCap = 0
    private var gatherDescKey = LongArray(0)
    private var gatherBuf = 0L; private var gatherBufCap = 0L
    private var gatherHost: ByteBuffer? = null

    /**
     * Итог тика — в запас чтений одним копированием: ядро copy_segments собирает на карте в один буфер флаги, кости у рамки,
     * счётчики широкой фазы и всё, что читает приём итога устройства тика (положения, скорости, длины покоя, выдержки,
     * множители, среда, давление), затем один download на хост (CudaDriver.cacheReads). Чтения ниже берут байты из запаса,
     * пока карта не менялась. Было ~25 копирований на тик: из многих потоков процессора разом они ждали драйвер по одному
     * (16 миров — приём итога 15–36 мс на мир, 28.11). Звать после конца тика на карте.
     */
    fun gatherTickResults() {
        val n = e.n
        segN = 0
        var at = 0L
        fun seg(ptr: Long, bytes: Long) {
            if (bytes <= 0L) return
            if (segN == segDev.size) {
                val c = 2 * segN
                segDev = segDev.copyOf(c); segBytes = segBytes.copyOf(c); segOff = segOff.copyOf(c); segHost = segHost.copyOf(c)
            }
            segDev[segN] = ptr; segBytes[segN] = bytes; segOff[segN] = at; segN++
            at += (bytes + 15) / 16 * 16
        }
        fun f(ptr: Long, count: Int) = seg(ptr, 4L * count)
        fun b(ptr: Long, count: Int) = seg(ptr, count.toLong())
        f(dErr, 1); b(dBoneHit, e.memberStart.size - 1)
        if (ce != null) seg(broadphase.countsPtr, broadphase.countsBytes)
        f(dPx, n); f(dPy, n); f(dPrevX, n); f(dPrevY, n); f(dVx, n); f(dVy, n); b(dInContact, n)
        f(dConRest, e.conRest.size); f(dTriRest2, e.triRest2.size)
        plastic?.let { b(dConHold, it.conGone.size); b(dTriHold, it.triHold.size) }
        f(dConCellScale, e.conCellScale.size); f(dTriCellScale, e.triCellScale.size)
        if (e.muscleScaleOf.isNotEmpty()) f(dMuscleScale, e.muscleScaleOf.size)
        f(dJitterX, n); f(dJitterY, n); f(dAnchorX, n); f(dAnchorY, n)
        val m = e.drag.organismCount
        if (m > 0) { f(dOrgDrift2, m); f(dFlowVX, m); f(dFlowVY, m); f(dComAccX, m); f(dComAccY, m) }
        val x = ce
        if (x != null && x.pressureOn) { f(dCtPressure, n); if (x.pressureN.isNotEmpty()) f(dCtPressureN, n) }
        if (segN == 0) return
        val total = at
        if (gatherBufCap < total) { cu.free(gatherBuf); gatherBufCap = maxOf(total, 2 * gatherBufCap); gatherBuf = cu.alloc(gatherBufCap) }
        // Описание отрезков (откуда, куда, сколько) — на карту, только если поменялось (обычно — один раз на заливку).
        val key = LongArray(3 * segN)
        for (k in 0 until segN) { key[k] = segDev[k]; key[segN + k] = segOff[k]; key[2 * segN + k] = segBytes[k] }
        if (gatherDescCap < segN) { cu.free(gatherDesc); gatherDescCap = maxOf(segN, 2 * gatherDescCap); gatherDesc = cu.alloc(24L * gatherDescCap); gatherDescKey = LongArray(0) }
        if (!key.contentEquals(gatherDescKey)) {
            val buf = MemoryUtil.memAlloc(24 * segN).order(ByteOrder.LITTLE_ENDIAN)
            try { for (v in key) buf.putLong(v); buf.flip(); cu.upload(gatherDesc, buf, 24L * segN) } finally { MemoryUtil.memFree(buf) }
            gatherDescKey = key
        }
        MemoryStack.stackPush().use { stack ->
            cu.launch(copyKernel, minOf(segN, 1024), 256, 0, KernelArgs(stack, 5).ptr(gatherDesc).ptr(gatherDesc + 8L * segN)
                .ptr(gatherDesc + 16L * segN).ptr(gatherBuf).int(segN).done())
        }
        var host = gatherHost
        if (host == null || host.capacity() < total) {
            if (host != null) MemoryUtil.memFree(host)
            host = MemoryUtil.memAlloc(maxOf(total, 2L * (host?.capacity() ?: 0)).toInt())
            gatherHost = host
        }
        cu.download(host!!, gatherBuf, total)
        val base = MemoryUtil.memAddress(host)
        for (k in 0 until segN) segHost[k] = base + segOff[k]
        cu.cacheReads(segDev, segBytes, segHost, segN)
    }

    fun readPositions(px: FloatArray, py: FloatArray) { cu.readFloats(dPx, px, e.n); cu.readFloats(dPy, py, e.n) }
    fun readPrev(prevX: FloatArray, prevY: FloatArray) { cu.readFloats(dPrevX, prevX, e.n); cu.readFloats(dPrevY, prevY, e.n) }
    fun readVy(vy: FloatArray) = cu.readFloats(dVy, vy, e.n)
    fun readInContact(): ByteArray = readBytes(dInContact, e.n)
    fun readBlocked(): ByteArray = readBytes(dBlocked, e.n)
    fun readBoneHits(): ByteArray = readBytes(dBoneHit, e.memberStart.size - 1)

    /** Список у порога набора [b] на карте. */
    fun nearList(b: Int): IntArray {
        val counts = IntArray(e.bucketCount); cu.readInts(dNearCount, counts)
        val all = IntArray(limits.itemRoom); if (all.isNotEmpty()) cu.readInts(dNearItems, all)
        val at = limits.startOf(b)
        return all.copyOfRange(at, at + counts[b])
    }

    /** Списки у порога всех наборов разом: [первый, второй) — по limStart выгрузки, счётчики — отдельно. */
    fun nearLists(): Pair<IntArray, IntArray> {
        val counts = IntArray(e.bucketCount); cu.readInts(dNearCount, counts)
        val all = IntArray(limits.itemRoom); if (all.isNotEmpty()) cu.readInts(dNearItems, all)
        // На карте список набора — на его месте пула пределов; сверке нужен порядок выгрузки (подряд по limStart).
        val out = IntArray(e.limItems.size)
        for (b in 0 until e.bucketCount) System.arraycopy(all, limits.startOf(b), out, e.limStart[b], counts[b])
        return out to counts
    }

    /**
     * Флаги ERR_* (law.cuh): 1 — блок крупнее 512 частиц, 2 — утолщение волокна не 0/0.5/1, 4 — событие топологии,
     * 8 — пара «кусок × организм» длиннее PASS_CHUNK, 16 — кусок сумм снятия импульса длиннее PASS_CHUNK; касания (contact.cuh):
     * 32 — поворот кости за проход больше π/4, 64 — пробитых рёбер за подшаг больше места под них; широкая фаза (pairs.cuh):
     * 128 — не хватило места (записи сеток, пары, партнёры клетки), 256 — клетка в обеих сетках сразу.
     */
    fun errors(): Int { val a = IntArray(1); cu.readInts(dErr, a); return a[0] }
    fun capHits(): Int { val a = IntArray(1); cu.readInts(dCapHits, a); return a[0] }
    fun eventAt(): IntArray { val a = IntArray(e.bucketCount); cu.readInts(dEventAt, a); return a }

    private fun readBytes(ptr: Long, count: Int): ByteArray {
        val buf = MemoryUtil.memAlloc(maxOf(1, count))
        try {
            if (count > 0) cu.download(buf, ptr, count.toLong())
            val out = ByteArray(count); buf.get(out, 0, count); return out
        } finally { MemoryUtil.memFree(buf) }
    }

    /** [reps] запусков [run] подряд; время карты на запуск, мс (события CUDA). */
    /** Плавность для графа тика: см. [substepLerps]. */
    var lerpsFixed = false

    /** Драйвер — цепочке тика (потоки и графы, CudaTick). */
    internal val driver: CudaDriver get() = cu

    /** Метка времени карты (событие CUDA в очереди) — для замера частей тика ([elapsed], затем [dropStamp]). */
    fun stamp(): Long { val ev = cu.event(); cu.record(ev); return ev }
    fun elapsed(a: Long, b: Long): Float { cu.waitEvent(b); return cu.elapsedMs(a, b) }
    fun dropStamp(ev: Long) = cu.destroyEvent(ev)

    fun timed(reps: Int, run: () -> Unit): Double {
        val start = cu.event(); val end = cu.event()
        try {
            cu.record(start)
            repeat(reps) { run() }
            cu.record(end); cu.waitEvent(end)
            return cu.elapsedMs(start, end).toDouble() / reps
        } finally { cu.destroyEvent(start); cu.destroyEvent(end) }
    }

    override fun close() {
        worldPool.free()
        for (pool in plans) pool.free()
        limits.free()
        tickArrays.free()
        cu.free(gatherBuf); gatherBuf = 0L; gatherBufCap = 0L
        cu.free(gatherDesc); gatherDesc = 0L; gatherDescCap = 0
        gatherHost?.let { MemoryUtil.memFree(it) }; gatherHost = null
        jointArrays.free()
        contactPool.free()
        clearJoints()
        plasticPool.free()
        sleepPool.free(); dSleepBits = 0L
        edgePool.free(); dConEdge = 0L; dConOfEdge = 0L; dConNext = 0L; dEdgeTriStart = 0L; dEdgeTris = 0L
        cu.free(dEvents); cu.free(dEventCount); dEvents = 0L; dEventCount = 0L; eventCap = 0
        cu.free(dWakes); cu.free(dWakeCount); dWakes = 0L; dWakeCount = 0L
        if (peekStream != 0L) { cu.streamDestroy(peekStream); peekStream = 0L }
        peekHost?.let { cu.freeHost(it) }; peekHost = null
        uploadStage.free()
        broadphase.close()
        cu.unload(module)
    }

    companion object {
        /** Нитей на блок у поштучных проходов (по частице на нить). */
        const val PARTICLE_THREADS = 256
        /** Нитей у пары «кусок × организм» (блок CUDA на пару): готовят слагаемые её частиц, складывает одна. */
        const val PAIR_BLOCK = 128
        /** Нитей на блок у прохода по организмам: по варпу — организмов сотни, так они расходятся по многим SM. */
        const val ORG_THREADS = 32
        /**
         * Нитей у куска сумм снятия импульса (momentum_chunks, блок CUDA на кусок): сортируют ключи куска и готовят
         * слагаемые, цепочки сумм ведут нити первого варпа.
         */
        const val MOM_THREADS = 256
        /** Нитей у отскока (rs_solve, один блок). */
        const val RS_THREADS = 256
        /** Проходов упоров в неподвижное — как FIXED_SWEEPS в substep.cu (сверка с законом — в init). */
        const val FIXED_SWEEPS = 4
        /**
         * Наибольшая сетка ядер с обходом шагом сетки (runEach): 1024 блока по 256 нитей — 262 тыс. нитей, больше чем
         * касаний и пар даже на миллионе частиц бывает за подшаг; больше — нить берёт несколько элементов.
         */
        const val GRID_CAP = 1024
        /** Блоков у ct_rigid (варп на кость, кости шагом сетки). */
        const val RIGID_GRID = 4096
        /** Плитка многоблочного скана — SCAN_TILE в tick.cuh. */
        const val SCAN_TILE = 4096
        /** Блоков по 1024 нити у многоблочных сканов (scan_*, gscan_*: плитки по очереди, кусок 21) — на все SM с запасом. */
        const val SCAN_GRID = 256
        /** Массивов во входе тика (указатели TickInput в substep.cu; число сверяет writeTick). */
        const val TICK_INPUT_ARRAYS = 20
        /** Массивов у липучек (указатели JointWorld). */
        const val JOINT_ARRAYS = 7
        // drag_particle — как DRAG_* в substep.cu.
        const val DRAG_TICK_BEGIN = 0
        const val DRAG_RESTORE = 1
    }
}
