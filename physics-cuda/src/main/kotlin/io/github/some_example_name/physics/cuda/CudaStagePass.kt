package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.BlockStageExport
import io.github.some_example_name.physics.BoneExport
import io.github.some_example_name.physics.StageSteps
import org.lwjgl.system.MemoryStack

/**
 * СТАДИИ БЛОКА НА КАРТЕ, КРОМЕ СВЯЗЕЙ (этап 2, CUDA_PORT.md): площади, изгибы и створки из stages.cu над копией выгрузки
 * (BlockStageExport). Расписание то же, что у связей: блок решателя — блок CUDA, шаги стадии — с барьером.
 */
class CudaStagePass(private val cu: CudaDriver, ptx: String) : AutoCloseable {
    private val module = cu.loadPtx(ptx)
    private val areasKernel = cu.function(module, "block_areas")
    private val bendsKernel = cu.function(module, "block_bends")
    private val flapsKernel = cu.function(module, "block_flaps")
    private val bonesKernel = cu.function(module, "block_bones")
    // Кости (BoneExport): своя выгрузка, положения — те же, что залил upload.
    private var bones: BoneExport? = null
    private val boneOwned = ArrayList<Long>()
    private var dBoneStart = 0L; private var dBlockBones = 0L; private var dMemberStart = 0L; private var dMembers = 0L
    private var dQx = 0L; private var dQy = 0L; private var dMatch = 0L; private var dBoneDx = 0L; private var dBoneDy = 0L

    /** Залить кости (после upload — положения берутся оттуда). */
    fun uploadBones(b: BoneExport) {
        for (p in boneOwned) cu.free(p); boneOwned.clear()
        bones = b
        fun k(p: Long): Long { boneOwned.add(p); return p }
        dBoneStart = k(cu.uploadInts(b.blockBoneStart)); dBlockBones = k(cu.uploadInts(b.blockBones))
        dMemberStart = k(cu.uploadInts(b.memberStart)); dMembers = k(cu.uploadInts(b.members))
        dQx = k(cu.uploadFloats(b.qx)); dQy = k(cu.uploadFloats(b.qy)); dMatch = k(cu.uploadFloats(b.matchWeight))
        dBoneDx = k(cu.uploadFloats(FloatArray(maxOf(1, b.members.size)))); dBoneDy = k(cu.uploadFloats(FloatArray(maxOf(1, b.members.size))))
    }

    fun bones() = MemoryStack.stackPush().use { stack ->
        val b = bones ?: return@use
        val args = KernelArgs(stack, 15)
            .ptr(dFirst).ptr(dBoneStart).ptr(dBlockBones).ptr(dMemberStart).ptr(dMembers).ptr(dQx).ptr(dQy).ptr(dMatch)
            .ptr(dPx).ptr(dPy).ptr(dInv).ptr(dBoneDx).ptr(dBoneDy).float(b.cap).ptr(dErr)
            .done()
        cu.launch(bonesKernel, e.blockCount, 32, 0, args)
    }
    private val owned = ArrayList<Long>()
    private fun keep(ptr: Long): Long { owned.add(ptr); return ptr }

    private lateinit var e: BlockStageExport
    private var dFirst = 0L; private var dPx = 0L; private var dPy = 0L; private var dInv = 0L; private var dErr = 0L
    private class Steps(val blockGroup: Long, val groupStart: Long, val items: Long, val widest: Int)
    private lateinit var areas: Steps; private lateinit var bends: Steps; private lateinit var flaps: Steps
    private var dTriA = 0L; private var dTriB = 0L; private var dTriC = 0L; private var dRest2 = 0L; private var dTriMuscle = 0L
    private var dMs = 0L; private var dTs = 0L; private var dKs = 0L; private var dAlive = 0L; private var dTriId = 0L; private var dFib = 0L
    private var dBendA = 0L; private var dBendB = 0L; private var dBendRest = 0L
    private var dFlapA = 0L; private var dFlapB = 0L; private var dFlapV = 0L; private var dFlapRest = 0L; private var dRamp = 0L
    private var dBodyX = 0L; private var dBodyY = 0L

    fun upload(export: BlockStageExport) {
        for (p in owned) cu.free(p); owned.clear()
        e = export
        dFirst = keep(cu.uploadInts(e.firstParticle))
        dPx = keep(cu.uploadFloats(e.px)); dPy = keep(cu.uploadFloats(e.py)); dInv = keep(cu.uploadFloats(e.invMass))
        dErr = keep(cu.uploadInts(IntArray(1)))
        areas = steps(e.areas); bends = steps(e.bends); flaps = steps(e.flaps)
        dTriA = keep(cu.uploadInts(e.triA)); dTriB = keep(cu.uploadInts(e.triB)); dTriC = keep(cu.uploadInts(e.triC))
        dRest2 = keep(cu.uploadFloats(e.triRest2)); dTriMuscle = keep(cu.uploadInts(e.triMuscle))
        dMs = keep(cu.uploadFloats(e.muscleScaleOf)); dTs = keep(cu.uploadFloats(e.triCellScale)); dKs = keep(cu.uploadFloats(e.triSoftness))
        dAlive = keep(cu.uploadBytes(e.triAliveById)); dTriId = keep(cu.uploadInts(e.triId)); dFib = keep(cu.uploadBytes(e.triFiberById))
        dBendA = keep(cu.uploadInts(e.bendA)); dBendB = keep(cu.uploadInts(e.bendB)); dBendRest = keep(cu.uploadFloats(e.bendRest))
        dFlapA = keep(cu.uploadInts(e.flapA)); dFlapB = keep(cu.uploadInts(e.flapB)); dFlapV = keep(cu.uploadInts(e.flapV))
        dFlapRest = keep(cu.uploadFloats(e.flapRest)); dRamp = keep(cu.uploadFloats(e.contactRamp))
        dBodyX = keep(cu.uploadFloats(e.bodyX)); dBodyY = keep(cu.uploadFloats(e.bodyY))
    }

    private fun steps(s: StageSteps): Steps {
        var widest = 0
        for (g in 0 until s.groupCount) widest = maxOf(widest, s.groupStart[g + 1] - s.groupStart[g])
        return Steps(keep(cu.uploadInts(s.blockGroup)), keep(cu.uploadInts(s.groupStart)), keep(cu.uploadInts(s.items)), widest)
    }

    /** Нитей на блок: как у связей (CudaLinkPass.autoThreads) — по самому широкому шагу стадии. */
    private fun threads(s: Steps): Int = System.getProperty("cuda.threads")?.toIntOrNull() ?: if (s.widest > 64) 128 else 32

    fun writePositions(px: FloatArray, py: FloatArray) { cu.writeFloats(dPx, px, e.n); cu.writeFloats(dPy, py, e.n) }
    fun readPositions(px: FloatArray, py: FloatArray) { cu.readFloats(dPx, px, e.n); cu.readFloats(dPy, py, e.n) }
    fun errors(): Int { val a = IntArray(1); cu.readInts(dErr, a); return a[0] }

    fun areas() = MemoryStack.stackPush().use { stack ->
        if (!e.areasOn) return@use
        var flags = 0
        if (e.cellScalesOn) flags = flags or 1
        if (e.softnessOn) flags = flags or 2
        if (e.fibersOn) flags = flags or 4
        val args = KernelArgs(stack, 26)
            .ptr(dFirst).ptr(areas.blockGroup).ptr(areas.groupStart).ptr(areas.items).ptr(dPx).ptr(dPy).ptr(dInv)
            .ptr(dTriA).ptr(dTriB).ptr(dTriC).ptr(dRest2).ptr(dTriMuscle).ptr(dMs).ptr(dTs).ptr(dKs)
            .ptr(dAlive).ptr(dTriId).ptr(dFib).int(e.triFiberById.size).int(flags).float(e.fiberK)
            .float(e.areaAlpha).float(e.areaAlphaInverted).float(e.areaMaxStep).float(BlockStageExport.AREA_PULL_CAP)
            .ptr(dErr)
            .done()
        cu.launch(areasKernel, e.blockCount, threads(areas), 0, args)
    }

    fun bends() = MemoryStack.stackPush().use { stack ->
        if (!e.bendOn) return@use
        val args = KernelArgs(stack, 12)
            .ptr(dFirst).ptr(bends.blockGroup).ptr(bends.groupStart).ptr(bends.items).ptr(dPx).ptr(dPy).ptr(dInv)
            .ptr(dBendA).ptr(dBendB).ptr(dBendRest).float(e.bendAlpha).ptr(dErr)
            .done()
        cu.launch(bendsKernel, e.blockCount, threads(bends), 0, args)
    }

    fun flaps() = MemoryStack.stackPush().use { stack ->
        val args = KernelArgs(stack, 17)
            .ptr(dFirst).ptr(flaps.blockGroup).ptr(flaps.groupStart).ptr(flaps.items).ptr(dPx).ptr(dPy).ptr(dInv)
            .ptr(dFlapA).ptr(dFlapB).ptr(dFlapV).ptr(dFlapRest).int(if (e.rampOn) 1 else 0).ptr(dRamp)
            .ptr(dBodyX).ptr(dBodyY).float(e.flapAlpha).ptr(dErr)
            .done()
        cu.launch(flapsKernel, e.blockCount, threads(flaps), 0, args)
    }

    /** [passes] проходов стадии [run] подряд; время карты на проход, мс (события CUDA). */
    fun timed(passes: Int, run: () -> Unit): Double {
        val start = cu.event(); val end = cu.event()
        try {
            cu.record(start)
            repeat(passes) { run() }
            cu.record(end); cu.waitEvent(end)
            return cu.elapsedMs(start, end).toDouble() / passes
        } finally { cu.destroyEvent(start); cu.destroyEvent(end) }
    }

    override fun close() {
        for (p in owned) cu.free(p); owned.clear()
        for (p in boneOwned) cu.free(p); boneOwned.clear()
        cu.unload(module)
    }
}
