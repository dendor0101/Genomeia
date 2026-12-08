package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.LinkPassExport
import org.lwjgl.system.MemoryStack

/**
 * ПРОХОД СВЯЗЕЙ БЛОКОВ НА КАРТЕ (этап 1, docs/CUDA_PORT.md): ядро block_links из links.cu над копией выгрузки
 * (LinkPassExport). Блок решателя — блок CUDA, частицы блока — в общей памяти, группы связей — с барьером между ними.
 *
 * Данные на карте — те же плоские массивы, что в BodyState (связи по номеру связи), плюс списки связей блоков и границы
 * групп. Залить один раз ([upload]), дальше гонять проходы ([run]) и читать положения ([readPositions]).
 *
 * Пока нет CUDA Toolkit (nvcc), links.cu не собран, и вместо него — ручной PTX того же расписания: links_plain.ptx
 * (обычная связь), links_plain_staged.ptx (она же, записи связей блока и границы групп — в общей памяти) и links_cells.ptx
 * (связь игры: клетки, мягкость, волокно при k = 0). Список аргументов у каждого свой — см. [run].
 */
class CudaLinkPass(private val cu: CudaDriver, ptx: String, val kernelName: String = KERNEL) : AutoCloseable {
    /** Ручное ядро только обычной связи (links_plain.ptx, до сборки links.cu): другой список аргументов. */
    val plainOnly = kernelName == KERNEL_PLAIN
    /** Ручное ядро обычной связи с записями связей блока в общей памяти (links_plain_staged.ptx). */
    val staged = kernelName == KERNEL_PLAIN_STAGED
    /** Ручное ядро связи игры — клетки, мягкость, волокно при k = 0 (links_cells.ptx, до сборки links.cu). */
    val cellsOnly = kernelName == KERNEL_CELLS
    private val module = cu.loadPtx(ptx)
    private val kernel = cu.function(module, kernelName)
    val registers: Int = cu.functionAttribute(kernel, CudaDriver.CU_FUNC_ATTRIBUTE_NUM_REGS)
    val staticShared: Int = cu.functionAttribute(kernel, CudaDriver.CU_FUNC_ATTRIBUTE_SHARED_SIZE_BYTES)

    private val owned = ArrayList<Long>()
    private fun keep(ptr: Long): Long { owned.add(ptr); return ptr }

    private lateinit var e: LinkPassExport
    private var dFirst = 0L; private var dBlockGroup = 0L; private var dGroupStart = 0L; private var dLinkOf = 0L
    private var dPx = 0L; private var dPy = 0L; private var dInv = 0L
    private var dA = 0L; private var dB = 0L; private var dRest = 0L; private var dMuscle = 0L
    private var dDead = 0L; private var dBoundary = 0L; private var dCs = 0L; private var dSoft = 0L
    private var dFiber = 0L; private var dMs = 0L; private var dErr = 0L
    private var dLinkStart = 0L; private var dRecAB = 0L; private var dRecRest = 0L; private var dRecMuscle = 0L
    /** Наибольшее число связей в блоке — размер записей в общей памяти у ядра с записями. */
    var maxBlockLinks = 0
        private set
    /** Наибольшее число уровней в блоке — их границы тоже в общей памяти. */
    var maxBlockLevels = 0
        private set
    /** Общая память ядра с записями: положения, записи связей, границы уровней. */
    val stagedShared: Int get() = 6144 + 12 * maxBlockLinks + 4 * (maxBlockLevels + 1)

    /**
     * Нитей на блок CUDA для залитой выгрузки: шаги до 64 связей (уровни нынешнего порядка — до 32) — один варп, шире
     * (порядок по цветам, до 250 связей в шаге) — 128. Замер 27.11 (обычная связь, цвета): 20 тыс. частиц — 32 нити 0.024 мс,
     * 128 — 0.012, 256 — 0.011; 100 тыс. — 0.039, 0.019, 0.016; связь игры на 100 тыс.: 0.072, 0.027, 0.031. -Dcuda.threads
     * задаёт число руками.
     */
    var autoThreads = THREADS
        private set

    /** Залить выгрузку на карту (повторный вызов — с новыми массивами; старые освобождаются). */
    fun upload(export: LinkPassExport) {
        freeAll()
        e = export
        var widest = 0
        for (g in 0 until e.groupCount) widest = maxOf(widest, e.groupStart[g + 1] - e.groupStart[g])
        autoThreads = System.getProperty("cuda.threads")?.toIntOrNull() ?: if (widest > 64) 128 else 32
        if (staged) uploadRecords()
        dFirst = keep(cu.uploadInts(e.firstParticle)); dBlockGroup = keep(cu.uploadInts(e.blockGroup))
        dGroupStart = keep(cu.uploadInts(e.groupStart)); dLinkOf = keep(cu.uploadInts(e.linkOf))
        dPx = keep(cu.uploadFloats(e.px)); dPy = keep(cu.uploadFloats(e.py)); dInv = keep(cu.uploadFloats(e.invMass))
        dA = keep(cu.uploadInts(e.conA)); dB = keep(cu.uploadInts(e.conB)); dRest = keep(cu.uploadFloats(e.conRest))
        dMuscle = keep(cu.uploadInts(e.conMuscle)); dDead = keep(cu.uploadBytes(e.conDead))
        dBoundary = keep(cu.uploadBytes(e.conBoundary)); dCs = keep(cu.uploadFloats(e.conCellScale))
        dSoft = keep(cu.uploadFloats(e.conSoftness)); dFiber = keep(cu.uploadFloats(e.conFiberC2))
        dMs = keep(cu.uploadFloats(e.muscleScaleOf)); dErr = keep(cu.uploadInts(IntArray(1)))
    }

    /**
     * Записи связей по порядку уровней (links_plain_staged.ptx): концы — номерами внутри блока (младшие 16 бит — первый,
     * следующие 15 — второй, старший бит — разрыв), длина покоя и номер мышцы. Те же значения, что у ядра по номеру связи.
     */
    private fun uploadRecords() {
        val l = e.linkOf.size
        val ab = IntArray(l); val rest = FloatArray(l); val muscle = IntArray(l)
        maxBlockLinks = 0; maxBlockLevels = 0
        for (b in 0 until e.blockCount) {
            val first = e.firstParticle[b]
            maxBlockLinks = maxOf(maxBlockLinks, e.linkStart[b + 1] - e.linkStart[b])
            maxBlockLevels = maxOf(maxBlockLevels, e.blockGroup[b + 1] - e.blockGroup[b])
            for (x in e.linkStart[b] until e.linkStart[b + 1]) {
                val c = e.linkOf[x]
                val a = e.conA[c] - first; val bb = e.conB[c] - first
                check(a in 0 until 512 && bb in 0 until 512) { "связь $c вне своего блока $b" }
                ab[x] = a or (bb shl 16) or (if (e.conDead[c].toInt() != 0) Int.MIN_VALUE else 0)
                rest[x] = e.conRest[c]; muscle[x] = e.conMuscle[c]
            }
        }
        dLinkStart = keep(cu.uploadInts(e.linkStart)); dRecAB = keep(cu.uploadInts(ab))
        dRecRest = keep(cu.uploadFloats(rest)); dRecMuscle = keep(cu.uploadInts(muscle))
    }

    /** Положения на карте — из [px], [py] (первые n). */
    fun writePositions(px: FloatArray, py: FloatArray) { cu.writeFloats(dPx, px, e.n); cu.writeFloats(dPy, py, e.n) }

    fun readPositions(px: FloatArray, py: FloatArray) { cu.readFloats(dPx, px, e.n); cu.readFloats(dPy, py, e.n) }

    /**
     * Флаги ошибок ядра (ERR_* в links.cu): 1 — блок крупнее 512 частиц, 2 — закон волокна, которого ядро не знает
     * (links.cu — утолщение кроме 0, 0.5 и 1; links_cells.ptx — кроме 0). 0 — всё в порядке. Ручные ядра обычной связи
     * флагов не ставят.
     */
    fun errors(): Int { val a = IntArray(1); cu.readInts(dErr, a); return a[0] }

    /** Один проход связей всех блоков, без ожидания конца (порядок запусков на карте сохраняется). */
    fun run(backwards: Boolean, threads: Int = autoThreads) = MemoryStack.stackPush().use { stack ->
        if (staged) {
            check(e.kind == LinkPassExport.KIND_PLAIN) { "ручное ядро считает только обычную связь, а мир — вариант ${e.kind}" }
            val args = KernelArgs(stack, 16)
                .ptr(dFirst).ptr(dBlockGroup).ptr(dGroupStart).ptr(dLinkStart)
                .ptr(dRecAB).ptr(dRecRest).ptr(dRecMuscle)
                .ptr(dPx).ptr(dPy).ptr(dInv).ptr(dMs)
                .float(e.alpha).float(LinkPassExport.MUSCLE_MAX_PULL_VALUE).int(if (backwards) 1 else 0)
                .int(maxBlockLinks).int(maxBlockLevels)
                .done()
            cu.launch(kernel, e.blockCount, threads, stagedShared, args)
            return@use
        }
        if (cellsOnly) {
            check(e.kind == LinkPassExport.KIND_CELLS || e.kind == LinkPassExport.KIND_SOFT_CELLS) {
                "ручное ядро считает только связь клеток (с мягкостью и без), а мир — вариант ${e.kind}"
            }
            val args = KernelArgs(stack, 24)
                .ptr(dFirst).ptr(dBlockGroup).ptr(dGroupStart).ptr(dLinkOf)
                .ptr(dPx).ptr(dPy).ptr(dInv)
                .ptr(dA).ptr(dB).ptr(dRest).ptr(dDead).ptr(dBoundary).ptr(dCs).ptr(dSoft).ptr(dFiber)
                .int(e.conFiberC2.size).float(e.alpha).int(if (e.kind == LinkPassExport.KIND_SOFT_CELLS) 1 else 0).float(e.fiberK)
                // Три отдельных параметра (не структура LawConst, как у links.cu): floats() дал бы один адрес на три.
                .float(LinkPassExport.MUSCLE_MAX_PULL_VALUE).float(LinkPassExport.LINK_MAX_STRETCH_VALUE)
                .float(LinkPassExport.RELAXED_STRETCH_DELTA)
                .int(if (backwards) 1 else 0).ptr(dErr)
                .done()
            cu.launch(kernel, e.blockCount, threads, 0, args)
            return@use
        }
        if (plainOnly) {
            check(e.kind == LinkPassExport.KIND_PLAIN) { "ручное ядро считает только обычную связь, а мир — вариант ${e.kind}" }
            val args = KernelArgs(stack, 16)
                .ptr(dFirst).ptr(dBlockGroup).ptr(dGroupStart).ptr(dLinkOf)
                .ptr(dPx).ptr(dPy).ptr(dInv)
                .ptr(dA).ptr(dB).ptr(dRest).ptr(dMuscle).ptr(dDead).ptr(dMs)
                .float(e.alpha).float(LinkPassExport.MUSCLE_MAX_PULL_VALUE).int(if (backwards) 1 else 0)
                .done()
            cu.launch(kernel, e.blockCount, threads, 0, args)
            return@use
        }
        val args = KernelArgs(stack, 24)
            .ptr(dFirst).ptr(dBlockGroup).ptr(dGroupStart).ptr(dLinkOf)
            .ptr(dPx).ptr(dPy).ptr(dInv)
            .ptr(dA).ptr(dB).ptr(dRest).ptr(dMuscle).ptr(dDead).ptr(dBoundary).ptr(dCs).ptr(dSoft)
            .ptr(dFiber).int(e.conFiberC2.size).ptr(dMs)
            .float(e.alpha).int(e.kind).float(e.fiberK).int(if (backwards) 1 else 0)
            .floats(LinkPassExport.MUSCLE_MAX_PULL_VALUE, LinkPassExport.LINK_MAX_STRETCH_VALUE, LinkPassExport.RELAXED_STRETCH_DELTA)
            .ptr(dErr)
            .done()
        cu.launch(kernel, e.blockCount, threads, 0, args)
    }

    /** [passes] проходов подряд (направление чередуется, начиная с [backwardsFirst]); время карты на проход, мс. */
    fun timed(passes: Int, backwardsFirst: Boolean, threads: Int = autoThreads): Double {
        val start = cu.event(); val end = cu.event()
        try {
            cu.record(start)
            for (p in 0 until passes) run(backwardsFirst != (p % 2 == 1), threads)
            cu.record(end); cu.waitEvent(end)
            return cu.elapsedMs(start, end).toDouble() / passes
        } finally { cu.destroyEvent(start); cu.destroyEvent(end) }
    }

    private fun freeAll() { for (p in owned) cu.free(p); owned.clear() }

    override fun close() { freeAll(); cu.unload(module) }

    companion object {
        const val KERNEL = "block_links"
        const val KERNEL_PLAIN = "block_links_plain"
        const val KERNEL_PLAIN_STAGED = "block_links_plain_staged"
        const val KERNEL_CELLS = "block_links_cells"

        /** Ресурс PTX ядра [kernel]. */
        fun ptxResource(kernel: String): String = when (kernel) {
            KERNEL -> "/cuda/links.ptx"
            KERNEL_PLAIN -> "/cuda/links_plain.ptx"
            KERNEL_CELLS -> "/cuda/links_cells.ptx"
            else -> "/cuda/links_plain_staged.ptx"
        }

        /**
         * Нитей на блок CUDA. Уровень связей блока у тел игроков — 4–7 связей (мир тел до 1000 клеток: 4.1 в среднем, около
         * 100 уровней на блок), так что хватает одного варпа: остальные нити только ждали бы барьер, а блоков на
         * мультипроцессоре помещается больше. Свойство -Dcuda.threads=N — для замера.
         */
        val THREADS: Int = System.getProperty("cuda.threads")?.toIntOrNull() ?: 32
    }
}
