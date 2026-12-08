package io.github.some_example_name.physics.cuda

import org.lwjgl.PointerBuffer
import org.lwjgl.system.Library
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.system.SharedLibrary
import org.lwjgl.system.libffi.FFICIF
import org.lwjgl.system.libffi.LibFFI
import java.nio.ByteBuffer

/**
 * ДРАЙВЕРНЫЙ API CUDA ИЗ KOTLIN (26.11.2026, docs/CUDA_PORT.md, этап 0).
 *
 * Привязки lwjgl-cuda кончились на LWJGL 3.3.6 и с ядром 3.4.1 несовместимы (14 из 69 нужных им вызовов JNI нет, в том
 * числе запуска ядра), а своя JNI-библиотека — это нативная сборка в проекте. Поэтому функции nvcuda.dll (она ставится
 * вместе с драйвером, тулкит для неё не нужен) зовутся через libffi из ядра LWJGL: описание вызова (ffi_prep_cif) готовится
 * один раз на функцию, вызов — ffi_call с аргументами на стеке LWJGL. Цена — микросекунды на вызов; за тик их единицы.
 *
 * Только Windows x64 (nvcuda.dll). Ошибка драйвера — исключение с именем кода (cuGetErrorName).
 */
class CudaDriver private constructor(private val lib: SharedLibrary) : AutoCloseable {
    /** Функция драйвера: адрес и готовое описание вызова; [types] — T_* аргументов, возврат всегда CUresult (int). */
    private class Fn(val name: String, val address: Long, val cif: FFICIF, val types: IntArray)

    /** Память описаний вызовов (FFICIF и массивы типов): живёт, пока жив драйвер. */
    private val owned = ArrayList<Long>()

    private fun fn(name: String, vararg types: Int): Fn {
        val address = lib.getFunctionAddress(name)
        check(address != 0L) { "в nvcuda.dll нет функции $name" }
        val cif = FFICIF.calloc()
        owned.add(cif.address())
        val atypes: PointerBuffer? = if (types.isEmpty()) null else MemoryUtil.memAllocPointer(types.size).also { buf ->
            owned.add(buf.address())
            for ((k, t) in types.withIndex()) buf.put(k, ffiType(t))
        }
        val r = LibFFI.ffi_prep_cif(cif, LibFFI.FFI_DEFAULT_ABI, LibFFI.ffi_type_sint32, atypes)
        check(r == LibFFI.FFI_OK) { "ffi_prep_cif $name: $r" }
        return Fn(name, address, cif, types)
    }

    private fun ffiType(t: Int): Long = when (t) {
        T_PTR -> LibFFI.ffi_type_pointer.address()
        T_U32 -> LibFFI.ffi_type_uint32.address()
        T_S32 -> LibFFI.ffi_type_sint32.address()
        T_U64 -> LibFFI.ffi_type_uint64.address()
        else -> error("тип аргумента $t")
    }

    /** Вызов [f] с аргументами [args] (каждый — 64-битное значение; 32-битные берутся младшей половиной). */
    private fun raw(f: Fn, vararg args: Long): Int {
        require(args.size == f.types.size) { "${f.name}: аргументов ${args.size}, ждём ${f.types.size}" }
        MemoryStack.stackPush().use { stack ->
            val n = f.types.size
            val slots = stack.calloc(8 * maxOf(1, n))
            val base = MemoryUtil.memAddress(slots)
            val values = if (n == 0) null else stack.mallocPointer(n)
            for (k in 0 until n) {
                val at = base + 8L * k
                if (f.types[k] == T_U32 || f.types[k] == T_S32) MemoryUtil.memPutInt(at, args[k].toInt())
                else MemoryUtil.memPutLong(at, args[k])
                values!!.put(k, at)
            }
            // libffi пишет целый ffi_arg (8 байт) даже для 32-битного возврата.
            val ret = stack.calloc(8)
            LibFFI.ffi_call(f.cif, f.address, ret, values)
            return ret.getInt(0)
        }
    }

    private fun call(f: Fn, vararg args: Long) {
        val r = raw(f, *args)
        if (r != 0) throw CudaException(f.name, r, errorName(r))
    }

    private val cuInit = fn("cuInit", T_U32)
    private val cuDriverGetVersion = fn("cuDriverGetVersion", T_PTR)
    private val cuDeviceGetCount = fn("cuDeviceGetCount", T_PTR)
    private val cuDeviceGet = fn("cuDeviceGet", T_PTR, T_S32)
    private val cuDeviceGetName = fn("cuDeviceGetName", T_PTR, T_S32, T_S32)
    private val cuDeviceGetAttribute = fn("cuDeviceGetAttribute", T_PTR, T_S32, T_S32)
    private val cuDeviceTotalMem = fn("cuDeviceTotalMem_v2", T_PTR, T_S32)
    private val cuDevicePrimaryCtxRetain = fn("cuDevicePrimaryCtxRetain", T_PTR, T_S32)
    private val cuDevicePrimaryCtxRelease = fn("cuDevicePrimaryCtxRelease_v2", T_S32)
    private val cuCtxSetCurrent = fn("cuCtxSetCurrent", T_PTR)
    private val cuCtxSynchronize = fn("cuCtxSynchronize")
    private val cuModuleLoadDataEx = fn("cuModuleLoadDataEx", T_PTR, T_PTR, T_U32, T_PTR, T_PTR)
    private val cuModuleUnload = fn("cuModuleUnload", T_PTR)
    private val cuModuleGetFunction = fn("cuModuleGetFunction", T_PTR, T_PTR, T_PTR)
    private val cuModuleGetGlobal = fn("cuModuleGetGlobal_v2", T_PTR, T_PTR, T_PTR, T_PTR)
    private val cuFuncGetAttribute = fn("cuFuncGetAttribute", T_PTR, T_S32, T_PTR)
    private val cuMemAlloc = fn("cuMemAlloc_v2", T_PTR, T_U64)
    private val cuMemFree = fn("cuMemFree_v2", T_U64)
    private val cuMemAllocHost = fn("cuMemAllocHost_v2", T_PTR, T_U64)
    private val cuMemFreeHost = fn("cuMemFreeHost", T_PTR)
    private val cuMemcpyHtoD = fn("cuMemcpyHtoD_v2", T_U64, T_PTR, T_U64)
    private val cuMemcpyDtoH = fn("cuMemcpyDtoH_v2", T_PTR, T_U64, T_U64)
    private val cuMemcpyDtoD = fn("cuMemcpyDtoD_v2", T_U64, T_U64, T_U64)
    private val cuMemcpyDtoHAsync = fn("cuMemcpyDtoHAsync_v2", T_PTR, T_U64, T_U64, T_PTR)
    private val cuLaunchKernel = fn("cuLaunchKernel", T_PTR, T_U32, T_U32, T_U32, T_U32, T_U32, T_U32, T_U32, T_PTR, T_PTR, T_PTR)
    private val cuEventCreate = fn("cuEventCreate", T_PTR, T_U32)
    private val cuEventRecord = fn("cuEventRecord", T_PTR, T_PTR)
    private val cuEventSynchronize = fn("cuEventSynchronize", T_PTR)
    private val cuEventElapsedTime = fn("cuEventElapsedTime", T_PTR, T_PTR, T_PTR)
    private val cuEventDestroy = fn("cuEventDestroy_v2", T_PTR)
    private val cuGetErrorName = fn("cuGetErrorName", T_S32, T_PTR)
    private val cuStreamCreate = fn("cuStreamCreate", T_PTR, T_U32)
    private val cuStreamDestroy = fn("cuStreamDestroy_v2", T_PTR)
    private val cuStreamSynchronize = fn("cuStreamSynchronize", T_PTR)
    private val cuStreamBeginCapture = fn("cuStreamBeginCapture_v2", T_PTR, T_U32)
    private val cuStreamEndCapture = fn("cuStreamEndCapture", T_PTR, T_PTR)
    private val cuGraphInstantiate = fn("cuGraphInstantiateWithFlags", T_PTR, T_PTR, T_U64)
    private val cuGraphLaunch = fn("cuGraphLaunch", T_PTR, T_PTR)
    private val cuGraphExecDestroy = fn("cuGraphExecDestroy", T_PTR)
    private val cuGraphDestroy = fn("cuGraphDestroy", T_PTR)
    private val cuGraphGetRootNodes = fn("cuGraphGetRootNodes", T_PTR, T_PTR, T_PTR)
    private val cuGraphNodeGetDependentNodes = fn("cuGraphNodeGetDependentNodes", T_PTR, T_PTR, T_PTR)
    private val cuGraphExecKernelNodeSetParams = fn("cuGraphExecKernelNodeSetParams", T_PTR, T_PTR, T_PTR)
    private val cuMemsetD8 = fn("cuMemsetD8_v2", T_U64, T_U32, T_U64)
    private val cuMemsetD32 = fn("cuMemsetD32_v2", T_U64, T_U32, T_U64)
    private val cuOccupancy = fn("cuOccupancyMaxActiveBlocksPerMultiprocessor", T_PTR, T_PTR, T_S32, T_U64)

    private fun errorName(code: Int): String = MemoryStack.stackPush().use { stack ->
        val p = stack.mallocPointer(1)
        if (raw(cuGetErrorName, code.toLong(), p.address()) != 0 || p.get(0) == 0L) "CUDA_ERROR_$code"
        else MemoryUtil.memASCII(p.get(0))
    }

    private fun outInt(f: Fn, vararg rest: Long): Int = MemoryStack.stackPush().use { stack ->
        val p = stack.callocInt(1)
        call(f, MemoryUtil.memAddress(p), *rest)
        p.get(0)
    }

    private fun outLong(f: Fn, vararg rest: Long): Long = MemoryStack.stackPush().use { stack ->
        val p = stack.callocLong(1)
        call(f, MemoryUtil.memAddress(p), *rest)
        p.get(0)
    }

    // --- Устройство и контекст ---

    val driverVersion: Int get() = outInt(cuDriverGetVersion)
    val deviceCount: Int get() = outInt(cuDeviceGetCount)
    fun device(ordinal: Int): Int = outInt(cuDeviceGet, ordinal.toLong())

    fun deviceName(device: Int): String = MemoryStack.stackPush().use { stack ->
        val buf = stack.calloc(256)
        call(cuDeviceGetName, MemoryUtil.memAddress(buf), 256L, device.toLong())
        MemoryUtil.memASCII(buf, MemoryUtil.memLengthNT1(buf))
    }

    fun attribute(attribute: Int, device: Int): Int = outInt(cuDeviceGetAttribute, attribute.toLong(), device.toLong())
    fun totalMemory(device: Int): Long = outLong(cuDeviceTotalMem, device.toLong())

    /** Первичный контекст устройства, сделанный текущим для этого потока (тот же, что берёт runtime API). */
    fun usePrimaryContext(device: Int): Long {
        val ctx = outLong(cuDevicePrimaryCtxRetain, device.toLong())
        call(cuCtxSetCurrent, ctx)
        primaryDevice = device
        return ctx
    }

    private var primaryDevice = -1

    fun synchronize() = call(cuCtxSynchronize)

    // --- Модули и функции ---

    /**
     * Модуль из текста PTX: драйвер сам переводит его под карту. Ошибка разбора — исключение с журналом драйвера
     * (CU_JIT_ERROR_LOG_BUFFER), а не только с кодом.
     */
    fun loadPtx(ptx: String): Long = MemoryStack.stackPush().use { stack ->
        // Текст PTX — в куче, а не на стеке LWJGL: стек 64 КБ, а PTX ядра бывает больше.
        val image = MemoryUtil.memUTF8(ptx, true)
        val logSize = 16 * 1024
        val log = MemoryUtil.memCalloc(logSize)
        try {
            val options = stack.ints(CU_JIT_ERROR_LOG_BUFFER, CU_JIT_ERROR_LOG_BUFFER_SIZE_BYTES)
            val values = stack.mallocPointer(2)
            values.put(0, MemoryUtil.memAddress(log)); values.put(1, logSize.toLong())
            val module = stack.callocLong(1)
            val r = raw(cuModuleLoadDataEx, MemoryUtil.memAddress(module), MemoryUtil.memAddress(image), 2L,
                MemoryUtil.memAddress(options), values.address())
            if (r != 0) throw CudaException("cuModuleLoadDataEx", r, errorName(r) + ": " + MemoryUtil.memASCII(log, MemoryUtil.memLengthNT1(log)))
            module.get(0)
        } finally { MemoryUtil.memFree(log); MemoryUtil.memFree(image) }
    }

    fun unload(module: Long) = call(cuModuleUnload, module)

    fun function(module: Long, name: String): Long = MemoryStack.stackPush().use { stack ->
        val f = stack.callocLong(1)
        call(cuModuleGetFunction, MemoryUtil.memAddress(f), module, MemoryUtil.memAddress(stack.ASCII(name, true)))
        f.get(0).also { functionNames[it] = name }
    }

    private val functionNames = HashMap<Long, String>()

    /**
     * Разбор цены по ядрам (замер, не для игры и не для графа): не null — каждый запуск обрамляется событиями CUDA и ждёт
     * своего конца, время и число запусков копятся по имени ядра (мс, штук).
     */
    var kernelProfile: HashMap<String, DoubleArray>? = null

    /** Переменная модуля [name] (__constant__ или __device__): адрес на карте и размер в байтах. */
    fun global(module: Long, name: String): Pair<Long, Long> = MemoryStack.stackPush().use { stack ->
        val ptr = stack.callocLong(1); val bytes = stack.callocLong(1)
        call(cuModuleGetGlobal, MemoryUtil.memAddress(ptr), MemoryUtil.memAddress(bytes), module,
            MemoryUtil.memAddress(stack.ASCII(name, true)))
        ptr.get(0) to bytes.get(0)
    }

    /** Сколько блоков ядра [function] по [threads] нитей помещается на один SM разом (регистры, общая память, нити). */
    fun blocksPerSm(function: Long, threads: Int): Int = outInt(cuOccupancy, function, threads.toLong(), 0L)

    fun functionAttribute(function: Long, attribute: Int): Int = MemoryStack.stackPush().use { stack ->
        val p = stack.callocInt(1)
        call(cuFuncGetAttribute, MemoryUtil.memAddress(p), attribute.toLong(), function)
        p.get(0)
    }

    // --- Память ---

    fun alloc(bytes: Long): Long {
        live()
        val p = outLong(cuMemAlloc, maxOf(bytes, 4L))
        if (POISON) memsetD8(p, 0xFF, maxOf(bytes, 4L))
        return p
    }

    /**
     * Закреплённая память хоста (cuMemAllocHost): копия с неё на карту идёт прямым доступом без промежуточной копии драйвера
     * — в 3–4 раза быстрее, чем из обычной памяти. Выделение дорогое (миллисекунды): брать с запасом и держать.
     */
    fun allocHost(bytes: Long): java.nio.ByteBuffer {
        live()
        val addr = outLong(cuMemAllocHost, maxOf(bytes, 16L))
        check(bytes < Int.MAX_VALUE) { "закреплённый буфер больше 2 ГБ" }
        return MemoryUtil.memByteBuffer(addr, bytes.toInt())
    }

    fun freeHost(buf: java.nio.ByteBuffer) { live(); call(cuMemFreeHost, MemoryUtil.memAddress0(buf)) }
    fun free(ptr: Long) { live(); if (ptr != 0L) { readsLive = false; call(cuMemFree, ptr) } }
    fun upload(dst: Long, src: ByteBuffer, bytes: Long) { live(); readsLive = false; call(cuMemcpyHtoD, dst, MemoryUtil.memAddress(src), bytes) }

    /** [bytes] байт карты из [src] в [dst] — копией на самой карте (поток по умолчанию). */
    fun copy(dst: Long, src: Long, bytes: Long) { live(); readsLive = false; if (bytes > 0) call(cuMemcpyDtoD, dst, src, bytes) }

    /** [count] байт карты с [dst] — значением [value] (заливка на самой карте, без копирования с хоста). */
    fun memsetD8(dst: Long, value: Int, count: Long) { live(); readsLive = false; if (count > 0) call(cuMemsetD8, dst, (value and 0xFF).toLong(), count) }

    /** [count] 32-битных слов карты с [dst] — значением [value]. */
    fun memsetD32(dst: Long, value: Int, count: Long) { live(); readsLive = false; if (count > 0) call(cuMemsetD32, dst, value.toLong() and 0xFFFFFFFFL, count) }

    /** Чтение с карты: из запаса [cacheReads], пока карта не менялась, иначе копированием. */
    fun download(dst: ByteBuffer, src: Long, bytes: Long) {
        live()
        if (readsLive) for (k in 0 until cachedN) {
            val dev = cachedDev[k]
            if (src >= dev && src + bytes <= dev + cachedBytes[k]) {
                MemoryUtil.memCopy(cachedHost[k] + (src - dev), MemoryUtil.memAddress(dst), bytes)
                return
            }
        }
        call(cuMemcpyDtoH, MemoryUtil.memAddress(dst), src, bytes)
    }

    /**
     * Чтение [bytes] байт с карты [src] в закреплённую память хоста [dstHost] по потоку [s] — не дожидаясь работы, уже
     * поставленной в другие потоки (у неблокирующего потока нет общей очереди с потоком по умолчанию), затем ожидание конца
     * самого чтения. Для слова остановки тика (вариант Б): карта ещё считает следующий подшаг, а хост уже видит прошлый.
     */
    fun peek(dstHost: Long, src: Long, bytes: Long, s: Long) {
        live()
        call(cuMemcpyDtoHAsync, dstHost, src, bytes, s)
        call(cuStreamSynchronize, s)
    }

    // Запас чтений (кусок 16): итог тика, собранный на карте в один буфер и принесённый одним копированием
    // (CudaSubstep.gatherTickResults) — download берёт байты отсюда, пока карта не менялась: любая запись, запуск, граф или
    // освобождение памяти запас гасит.
    private var cachedDev = LongArray(0); private var cachedBytes = LongArray(0); private var cachedHost = LongArray(0)
    private var cachedN = 0
    private var readsLive = false

    /** Отрезки карты [dev] длиной [bytes] лежат в памяти хоста по адресам [host] (до следующей перемены на карте). */
    fun cacheReads(dev: LongArray, bytes: LongArray, host: LongArray, count: Int) {
        cachedDev = dev; cachedBytes = bytes; cachedHost = host; cachedN = count; readsLive = true
    }

    // --- Запуск ---

    /**
     * Поток запусков и меток времени: 0 — поток по умолчанию. Во время записи графа ([beginCapture]) — поток записи
     * (неблокирующий: не ждёт поток по умолчанию и не ждётся им — порядок с копированиями хоста держит вызывающий).
     */
    var stream = 0L

    /**
     * Запуски по порядку (кусок 25) — то, что запись графа берёт у запуска с собой: ядро, сетка, блок, общая память и
     * значения аргументов (их отпечаток, KernelArgs.valuesHash); [nodes] — узлы записанного графа тем же порядком. Память
     * карты, в том числе структуры в памяти констант, ядра читают уже при проигрывании графа — её в записи нет.
     */
    class LaunchTrace {
        var n = 0; private set
        var func = LongArray(1024); var grid = IntArray(1024); var block = IntArray(1024); var shared = IntArray(1024)
        var args = LongArray(1024)
        var nodes = LongArray(0)

        fun add(f: Long, g: Int, b: Int, s: Int, a: Long) {
            if (n == func.size) {
                val c = 2 * n
                func = func.copyOf(c); grid = grid.copyOf(c); block = block.copyOf(c); shared = shared.copyOf(c); args = args.copyOf(c)
            }
            func[n] = f; grid[n] = g; block[n] = b; shared[n] = s; args[n] = a; n++
        }
    }

    /** Пока не null — каждый запуск дописывается сюда (запись графа). */
    var trace: LaunchTrace? = null

    // Сверка графа сухим прогоном ([beginCheck]): запуски не идут на карту, а сверяются по порядку с записанными; запуск с тем
    // же ядром, но другими сеткой или аргументами правит свой узел в готовом графе (cuGraphExecKernelNodeSetParams); другое
    // ядро или другое число запусков — граф негоден. Любой другой вызов карты в сухом прогоне — ошибка ([live]).
    private var checkTrace: LaunchTrace? = null
    private var checkExec = 0L
    private var checkAt = 0
    private var checkBroken = false
    /** Узлов графа, поправленных последней сверкой. */
    var checkUpdated = 0; private set

    private fun live() = check(checkTrace == null) { "в сухом прогоне запусков (CudaTick) — вызов карты, а не запуск ядра" }

    /** Начать сверку готового графа [exec], записанного запусками [t]. */
    fun beginCheck(t: LaunchTrace, exec: Long) {
        checkTrace = t; checkExec = exec; checkAt = 0; checkBroken = false; checkUpdated = 0
    }

    /** Конец сверки: true — граф годен (поправленные узлы уже в нём). */
    fun endCheck(): Boolean {
        val t = checkTrace ?: return false
        checkTrace = null
        return !checkBroken && checkAt == t.n
    }

    private fun checkLaunch(t: LaunchTrace, function: Long, gridX: Int, blockX: Int, sharedBytes: Int, params: PointerBuffer) {
        val k = checkAt++
        if (checkBroken) return
        if (k >= t.n || t.func[k] != function) { checkBroken = true; return }
        val a = KernelArgs.valuesHash(params)
        if (t.grid[k] == gridX && t.block[k] == blockX && t.shared[k] == sharedBytes && t.args[k] == a) return
        // CUDA_KERNEL_NODE_PARAMS: ядро (8 байт), сетка и блок (по 3 uint), общая память (uint), выравнивание, адреса
        // аргументов, extra — 56 байт. Значения аргументов драйвер копирует сразу.
        MemoryStack.stackPush().use { stack ->
            val p = stack.calloc(56)
            p.putLong(0, function)
            p.putInt(8, gridX); p.putInt(12, 1); p.putInt(16, 1)
            p.putInt(20, blockX); p.putInt(24, 1); p.putInt(28, 1)
            p.putInt(32, sharedBytes)
            p.putLong(40, params.address()); p.putLong(48, 0L)
            call(cuGraphExecKernelNodeSetParams, checkExec, t.nodes[k], MemoryUtil.memAddress(p))
        }
        t.grid[k] = gridX; t.block[k] = blockX; t.shared[k] = sharedBytes; t.args[k] = a
        checkUpdated++
    }

    /**
     * Запуск ядра на [stream]. [params] — адреса значений аргументов ядра по порядку (как kernelParams у cuLaunchKernel):
     * готовит их [KernelArgs].
     */
    fun launch(function: Long, gridX: Int, blockX: Int, sharedBytes: Int, params: PointerBuffer) {
        trace?.add(function, gridX, blockX, sharedBytes, KernelArgs.valuesHash(params))
        val checking = checkTrace
        if (checking != null) { checkLaunch(checking, function, gridX, blockX, sharedBytes, params); return }
        readsLive = false
        val prof = kernelProfile
        if (prof == null) {
            call(cuLaunchKernel, function, gridX.toLong(), 1L, 1L, blockX.toLong(), 1L, 1L, sharedBytes.toLong(), stream,
                params.address(), 0L)
            return
        }
        val a = event(); val b = event()
        record(a)
        call(cuLaunchKernel, function, gridX.toLong(), 1L, 1L, blockX.toLong(), 1L, 1L, sharedBytes.toLong(), stream,
            params.address(), 0L)
        record(b); waitEvent(b)
        val ms = elapsedMs(a, b).toDouble()
        destroyEvent(a); destroyEvent(b)
        val t = prof.getOrPut(functionNames[function] ?: "?") { DoubleArray(2) }
        t[0] += ms; t[1] += 1.0
    }

    // --- Потоки и графы (цепочка тика: тик записывается один раз и дальше проигрывается целиком) ---

    /** Неблокирующий поток (CU_STREAM_NON_BLOCKING). */
    fun streamCreate(): Long = outLong(cuStreamCreate, 1L)
    fun streamDestroy(s: Long) { if (s != 0L) call(cuStreamDestroy, s) }
    fun streamSync(s: Long) { live(); call(cuStreamSynchronize, s) }

    /** Начать запись запусков потока [s] в граф (CU_STREAM_CAPTURE_MODE_RELAXED). */
    fun beginCapture(s: Long) = call(cuStreamBeginCapture, s, 2L)

    /** Закончить запись: граф. */
    fun endCapture(s: Long): Long = MemoryStack.stackPush().use { stack ->
        val p = stack.callocLong(1)
        call(cuStreamEndCapture, s, MemoryUtil.memAddress(p))
        p.get(0)
    }

    fun graphInstantiate(graph: Long): Long = outLong(cuGraphInstantiate, graph, 0L)

    /**
     * Узлы графа, записанного с одного потока, по порядку запусков: запись одного потока — цепочка, у каждого узла не больше
     * одного следующего. [count] — сколько запусков было (проверка: столько узлов и есть).
     */
    fun graphChain(graph: Long, count: Int): LongArray = MemoryStack.stackPush().use { stack ->
        val out = LongArray(count)
        val one = stack.callocLong(1); val num = stack.callocLong(1)
        num.put(0, 1L)
        call(cuGraphGetRootNodes, graph, MemoryUtil.memAddress(one), MemoryUtil.memAddress(num))
        var k = 0
        while (num.get(0) == 1L && k < count) {
            out[k++] = one.get(0)
            num.put(0, 1L)
            call(cuGraphNodeGetDependentNodes, out[k - 1], MemoryUtil.memAddress(one), MemoryUtil.memAddress(num))
        }
        check(k == count && num.get(0) == 0L) { "граф тика не цепочка из $count узлов: пройдено $k, следующих ${num.get(0)}" }
        out
    }
    fun graphLaunch(exec: Long, s: Long) { live(); readsLive = false; call(cuGraphLaunch, exec, s) }
    fun graphExecDestroy(exec: Long) { if (exec != 0L) call(cuGraphExecDestroy, exec) }
    fun graphDestroy(graph: Long) { if (graph != 0L) call(cuGraphDestroy, graph) }

    // --- События-таймеры ---

    fun event(): Long = outLong(cuEventCreate, 0L)
    fun record(event: Long) { live(); call(cuEventRecord, event, stream) }
    fun waitEvent(event: Long) { live(); call(cuEventSynchronize, event) }
    fun destroyEvent(event: Long) = call(cuEventDestroy, event)

    /** Время между событиями, мс (разрешение драйвера — около полумикросекунды). */
    fun elapsedMs(start: Long, end: Long): Float = MemoryStack.stackPush().use { stack ->
        val p = stack.callocFloat(1)
        call(cuEventElapsedTime, MemoryUtil.memAddress(p), start, end)
        p.get(0)
    }

    override fun close() {
        if (primaryDevice >= 0) { raw(cuDevicePrimaryCtxRelease, primaryDevice.toLong()); primaryDevice = -1 }
        for (a in owned) MemoryUtil.nmemFree(a)
        owned.clear()
        lib.free()
    }

    companion object {
        const val T_PTR = 0
        const val T_U32 = 1
        const val T_S32 = 2
        const val T_U64 = 3

        const val CU_DEVICE_ATTRIBUTE_MULTIPROCESSOR_COUNT = 16
        const val CU_DEVICE_ATTRIBUTE_CLOCK_RATE = 13
        const val CU_DEVICE_ATTRIBUTE_COMPUTE_CAPABILITY_MAJOR = 75
        const val CU_DEVICE_ATTRIBUTE_COMPUTE_CAPABILITY_MINOR = 76
        const val CU_DEVICE_ATTRIBUTE_KERNEL_EXEC_TIMEOUT = 17

        const val CU_FUNC_ATTRIBUTE_NUM_REGS = 4
        const val CU_FUNC_ATTRIBUTE_SHARED_SIZE_BYTES = 1

        private const val CU_JIT_ERROR_LOG_BUFFER = 5
        private const val CU_JIT_ERROR_LOG_BUFFER_SIZE_BYTES = 6

        /**
         * Сверки (-Dcuda.poison=1, у cudaSubstepCheck по умолчанию): свежая память карты — байты 0xFF (у float — NaN, у int —
         * −1), а не то, что отдал драйвер. В процессе без OpenGL свежая память обычно нулевая, и ядро, которое читает незалитое
         * место, у сверки сошлось бы с Kotlin случайно (ноль — частое верное начало), а в игре — нет. Отравленное расходится с
         * эталоном сразу. В игре выключено (ни одной лишней заливки).
         */
        private val POISON = System.getProperty("cuda.poison") == "1"

        /** Драйвер CUDA этой машины: nvcuda.dll и cuInit. Нет драйвера или карты NVIDIA — исключение. */
        fun open(): CudaDriver {
            val lib = Library.loadNative(CudaDriver::class.java, "org.lwjgl", "nvcuda")
            val d = CudaDriver(lib)
            d.call(d.cuInit, 0L)
            return d
        }
    }
}

class CudaException(val function: String, val code: Int, val codeName: String) :
    RuntimeException("$function: $codeName ($code)")

/**
 * Аргументы ядра для cuLaunchKernel: у каждого — своё место на стеке LWJGL, а [pointers] — их адреса по порядку.
 * Жить должны до возврата launch (драйвер копирует значения при запуске). За последним адресом — ещё одно место:
 * отпечаток значений аргументов (CudaDriver.launchHash, кусок 25). Драйвер CUDA его не читает — адресов он берёт столько,
 * сколько параметров у ядра.
 */
class KernelArgs(private val stack: MemoryStack, private val capacity: Int) {
    val pointers: PointerBuffer = stack.mallocPointer(capacity + 1)
    private var count = 0
    private var hash = HASH_START

    fun ptr(value: Long): KernelArgs { val p = stack.mallocLong(1); p.put(0, value); hash = fnvMix(hash, value); return add(MemoryUtil.memAddress(p)) }
    fun int(value: Int): KernelArgs { val p = stack.mallocInt(1); p.put(0, value); hash = fnvMix(hash, value.toLong()); return add(MemoryUtil.memAddress(p)) }
    fun float(value: Float): KernelArgs {
        val p = stack.mallocFloat(1); p.put(0, value); hash = fnvMix(hash, value.toRawBits().toLong()); return add(MemoryUtil.memAddress(p))
    }

    /** Структура из float подряд (выравнивание 4) — например LawConst ядра связей. */
    fun floats(vararg values: Float): KernelArgs {
        val p = stack.mallocFloat(values.size)
        for ((k, v) in values.withIndex()) { p.put(k, v); hash = fnvMix(hash, v.toRawBits().toLong()) }
        return add(MemoryUtil.memAddress(p))
    }

    private fun add(address: Long): KernelArgs { pointers.put(count++, address); return this }

    /**
     * Буфер адресов ровно на добавленные аргументы. Драйвер берёт число параметров из самого ядра и читает столько адресов,
     * сколько их там, — недобор роняет процесс в nvcuda.dll (26.11: floats() вместо трёх float()). Поэтому число
     * аргументов обязано совпасть с объявленной ёмкостью. Отпечаток значений — сразу за ними ([valuesHash]).
     */
    fun done(): PointerBuffer {
        check(count == capacity) { "аргументов ядра $count, а объявлено $capacity" }
        pointers.put(count, hash)
        pointers.limit(count); return pointers
    }

    companion object {
        /** Начало отпечатков FNV (запусков и значений аргументов). */
        const val HASH_START = -0x340d631b7bdddcdbL

        /** Отпечаток значений аргументов из буфера [done]: он лежит сразу за последним адресом. */
        fun valuesHash(params: PointerBuffer): Long = MemoryUtil.memGetLong(params.address() + 8L * params.remaining())
    }
}
