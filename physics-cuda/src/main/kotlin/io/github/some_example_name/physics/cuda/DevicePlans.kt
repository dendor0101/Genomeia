package io.github.some_example_name.physics.cuda

import io.github.some_example_name.physics.IndexRuns

/**
 * ПЛАНЫ НАБОРОВ НА КАРТЕ ПО МЕСТАМ (задание автора 29.11: события на карте — инкрементально и локально, docs/CUDA_PORT.md).
 *
 * План стадии у набора b — шаги (уровни зависимостей) и номера ограничений по шагам. Прежде все наборы лежали на карте
 * подряд (StageSteps выгрузки), и смена плана одного набора сдвигала планы всех следующих: после разрыва связи на карту
 * заново шли планы всего мира. Здесь у набора своё место с запасом: шаги — [group[b], groupEnd[b]) в [starts] (начало
 * номеров шага; на месте groupEnd[b] — конец номеров набора, так ядро берёт границу шага как starts[g + 1]), номера — в
 * [items]. Набор сменил план — пишется только его место, а не поместился — новое место в конце пула; прежнее становится
 * мусором. Мусора стало больше живого — пул раскладывается заново целиком (редко). Ядра читают group/groupEnd/starts/items
 * (поля XGroup, XGroupEnd, XGroupStart, XItems в DeviceWorld).
 *
 * [steps] = false — список без шагов (пределы длины): номера набора — [group[b], groupEnd[b]) в [items], [starts] нет.
 *
 * Байты на карте те же, что дала бы раскладка подряд, только места другие: результат ядер от места не зависит.
 */
internal class PlanPool(private val cu: CudaDriver, private val stage: UploadStage, private val steps: Boolean = true) {
    private var buckets = 0
    private var group = IntArray(0)
    private var groupEnd = IntArray(0)
    /** Место набора: начало и ёмкость в шагах (с концом набора) и в номерах. */
    private var gAt = IntArray(0); private var gCap = IntArray(0)
    private var iAt = IntArray(0); private var iCap = IntArray(0)
    private var starts = IntArray(0)
    private var items = IntArray(0)
    private var gUsed = 0; private var iUsed = 0
    private var gLive = 0; private var iLive = 0
    /**
     * Места наборов, у которых место есть (сумма ёмкостей): мусор пула — [gUsed] − [gRooms]. Уплотнение — когда мусора
     * больше живых мест. Прежде мерилось живыми числами (gLive): у стадии с двумя-тремя шагами на набор место — шаги + ¼ + 4,
     * то есть больше двух живых, и условие «мусора больше живого» было верно сразу после раскладки — каждая правка плана после
     * события раскладывала весь пул заново и заливала его целиком (30.11, миллион: ~три четверти цены планов в заливке
     * посреди тика).
     */
    private var gRooms = 0; private var iRooms = 0

    /** Массивы на карте и их ёмкость (в числах). */
    var dGroup = 0L; private set
    var dGroupEnd = 0L; private set
    var dStarts = 0L; private set
    var dItems = 0L; private set
    private var dBucketCap = 0; private var dStartsCap = 0; private var dItemsCap = 0

    /** Наборы, места и концы, записанные после последнего [flush]. */
    private val dirtyBuckets = IndexRuns()
    private val dirtyStarts = IndexRuns()
    private val dirtyItems = IndexRuns()
    private var whole = true

    /** Самый широкий шаг (нитей на блок CUDA): растёт, а не убывает — лишние нити результат не меняют. */
    var widest = 0; private set
    /** Номеров во всех наборах (место пределов длины для ближнего списка — по нему). */
    val itemRoom: Int get() = items.size

    /** Первый шаг набора [b] (у списка без шагов — первый номер). */
    fun startOf(b: Int): Int = group[b]

    /** Сверка (заливка по кускам, -Dcuda.patchCheck): план набора [b] на хосте — [levels] и [itemsOf]? null — да. */
    fun mismatch(b: Int, levels: IntArray, itemsOf: IntArray): String? {
        if (b >= buckets) return "набора нет (наборов $buckets)"
        if (steps) {
            val g0 = group[b]; val k = groupEnd[b] - g0
            if (k != levels.size) return "шагов $k против ${levels.size}"
            val base = starts[g0]
            for (l in 0 until k) if (starts[g0 + l] - base != levels[l]) return "начало шага $l"
            if (starts[groupEnd[b]] - base != itemsOf.size) return "номеров ${starts[groupEnd[b]] - base} против ${itemsOf.size}"
            for (q in itemsOf.indices) if (items[base + q] != itemsOf[q]) return "номер $q: ${items[base + q]} против ${itemsOf[q]}"
        } else {
            if (groupEnd[b] - group[b] != itemsOf.size) return "номеров ${groupEnd[b] - group[b]} против ${itemsOf.size}"
            for (q in itemsOf.indices) if (items[group[b] + q] != itemsOf[q]) return "номер $q"
        }
        return null
    }

    /**
     * Все наборы заново подряд, с запасом: [count] наборов, план набора b — [levels] (начала шагов от начала набора) и
     * [itemsOf] (номера по шагам).
     */
    fun rebuild(count: Int, levels: (Int) -> IntArray, itemsOf: (Int) -> IntArray) {
        val lvs = arrayOfNulls<IntArray>(count); val its = arrayOfNulls<IntArray>(count)
        for (b in 0 until count) { lvs[b] = levels(b); its[b] = itemsOf(b) }
        rebuildFrom(count, lvs, its)
    }

    /** То же по готовым планам (уплотнение: без функций с номером набора — их вызов упаковывает номер в объект). */
    private fun rebuildFrom(count: Int, lvs: Array<IntArray?>, its: Array<IntArray?>) {
        buckets = count
        whole = true
        group = IntArray(count); groupEnd = IntArray(count)
        gAt = IntArray(count); gCap = IntArray(count); iAt = IntArray(count); iCap = IntArray(count)
        var gTotal = 0; var iTotal = 0
        for (b in 0 until count) {
            val lv = lvs[b]!!; val it = its[b]!!
            gCap[b] = if (steps) room(lv.size + 1) else 0; iCap[b] = room(it.size)
            gAt[b] = gTotal; iAt[b] = iTotal
            gTotal += gCap[b]; iTotal += iCap[b]
        }
        starts = IntArray(maxOf(gTotal, 1)); items = IntArray(maxOf(iTotal, 1))
        gUsed = gTotal; iUsed = iTotal; gLive = 0; iLive = 0; gRooms = gTotal; iRooms = iTotal
        widest = 0
        for (b in 0 until count) place(b, lvs[b]!!, its[b]!!)
        whole = true
    }

    /**
     * НОВОЕ ТЕЛО (29.11): у Kotlin наборы швов [oldSeam, oldBuckets) уехали на [delta] номеров дальше, всего наборов стало
     * [newBuckets] (ConstraintBlocks.shiftsSince). Планы швов переезжают вместе с ними (меняется только номер — места те же),
     * освободившиеся и новые наборы — без места: их планы пишет [set] (их версий на карте нет).
     */
    fun shiftBuckets(oldSeam: Int, oldBuckets: Int, delta: Int, newBuckets: Int) {
        check(oldBuckets == buckets) { "сдвиг наборов с $oldBuckets, а на карте их $buckets" }
        group = group.copyOf(newBuckets); groupEnd = groupEnd.copyOf(newBuckets)
        gAt = gAt.copyOf(newBuckets); gCap = gCap.copyOf(newBuckets); iAt = iAt.copyOf(newBuckets); iCap = iCap.copyOf(newBuckets)
        for (b in oldBuckets until newBuckets) unplaced(b)
        if (delta > 0) for (b in oldBuckets - 1 downTo oldSeam) {
            val d = b + delta
            group[d] = group[b]; groupEnd[d] = groupEnd[b]; gAt[d] = gAt[b]; gCap[d] = gCap[b]; iAt[d] = iAt[b]; iCap[d] = iCap[b]
            unplaced(b)
        }
        buckets = newBuckets
        if (!whole) dirtyBuckets.add(oldSeam, newBuckets)
    }

    /** Набор без места (после сдвига): его план ещё не записан — пустой, а [set] заводит ему место, не вычитая прежнего. */
    private fun unplaced(b: Int) {
        group[b] = 0; groupEnd[b] = 0; gAt[b] = 0; gCap[b] = UNPLACED; iAt[b] = 0; iCap[b] = UNPLACED
    }

    /** План набора [b] заново (версия набора у Kotlin сменилась): на его место или, не поместился, — новое в конце. */
    fun set(b: Int, levels: IntArray, itemsOf: IntArray) {
        val needG = if (steps) levels.size + 1 else 0
        if (gCap[b] == UNPLACED || needG > gCap[b] || itemsOf.size > iCap[b]) {
            if (gCap[b] != UNPLACED) {
                gLive -= if (steps) groupEnd[b] - group[b] + 1 else 0
                iLive -= usedItems(b)
                gRooms -= gCap[b]; iRooms -= iCap[b]
            }
            gCap[b] = if (steps) room(needG) else 0; iCap[b] = room(itemsOf.size)
            gAt[b] = gUsed; iAt[b] = iUsed
            gUsed += gCap[b]; iUsed += iCap[b]
            gRooms += gCap[b]; iRooms += iCap[b]
            // Пул вырос: прежнее на карте то же (место на карте растёт копией на самой карте, ensure), новое — отрезками.
            if (gUsed > starts.size) starts = starts.copyOf(maxOf(gUsed, starts.size + starts.size / 2))
            if (iUsed > items.size) items = items.copyOf(maxOf(iUsed, items.size + items.size / 2))
        } else {
            gLive -= if (steps) groupEnd[b] - group[b] + 1 else 0
            iLive -= usedItems(b)
        }
        place(b, levels, itemsOf)
        // Мусора больше живых мест — всё заново подряд (планы наборов те же).
        if (iUsed - iRooms > maxOf(iRooms, 4096) || (steps && gUsed - gRooms > maxOf(gRooms, 4096))) compactAll()
    }

    private fun usedItems(b: Int): Int =
        if (steps) starts[groupEnd[b]] - starts[group[b]] else groupEnd[b] - group[b]

    private fun place(b: Int, levels: IntArray, itemsOf: IntArray) {
        val i0 = iAt[b]
        System.arraycopy(itemsOf, 0, items, i0, itemsOf.size)
        if (steps) {
            val g0 = gAt[b]
            for (l in levels.indices) {
                starts[g0 + l] = i0 + levels[l]
                val end = if (l + 1 < levels.size) levels[l + 1] else itemsOf.size
                if (end - levels[l] > widest) widest = end - levels[l]
            }
            starts[g0 + levels.size] = i0 + itemsOf.size
            group[b] = g0; groupEnd[b] = g0 + levels.size
            gLive += levels.size + 1
            if (!whole) dirtyStarts.add(g0, g0 + levels.size + 1)
        } else {
            group[b] = i0; groupEnd[b] = i0 + itemsOf.size
        }
        iLive += itemsOf.size
        if (!whole) { dirtyItems.add(i0, i0 + itemsOf.size); dirtyBuckets.add(b, b + 1) }
    }

    private fun compactAll() {
        val count = buckets
        val lvs = arrayOfNulls<IntArray>(count); val its = arrayOfNulls<IntArray>(count)
        for (b in 0 until count) {
            val g0 = group[b]
            if (steps) {
                val k = groupEnd[b] - g0
                val base = starts[g0]
                lvs[b] = IntArray(k) { starts[g0 + it] - base }
                its[b] = items.copyOfRange(base, starts[groupEnd[b]])
            } else {
                lvs[b] = IntArray(0)
                its[b] = items.copyOfRange(g0, groupEnd[b])
            }
        }
        rebuildFrom(count, lvs, its)
    }

    /**
     * Записанное — на карту через [stage]: целиком после [rebuild] (и в первый раз), иначе только задетые места. Наборов
     * стало больше места на карте — их начала и концы заново целиком (O(наборов)); пул шагов и номеров вырос — место на карте
     * растёт копией на самой карте, а на неё идут только задетые места (новое тело, 29.11).
     */
    fun flush() {
        val first = dGroup == 0L
        val bucketsMoved = ensure()
        if (whole || first) {
            stage.ints(dGroup, group, 0, buckets); stage.ints(dGroupEnd, groupEnd, 0, buckets)
            if (steps) stage.ints(dStarts, starts, 0, starts.size)
            stage.ints(dItems, items, 0, items.size)
        } else {
            if (bucketsMoved) { stage.ints(dGroup, group, 0, buckets); stage.ints(dGroupEnd, groupEnd, 0, buckets) }
            else dirtyBuckets.forEach { from, to -> stage.ints(dGroup + 4L * from, group, from, to - from); stage.ints(dGroupEnd + 4L * from, groupEnd, from, to - from) }
            if (steps) dirtyStarts.forEach { from, to -> stage.ints(dStarts + 4L * from, starts, from, to - from) }
            dirtyItems.forEach { from, to -> stage.ints(dItems + 4L * from, items, from, to - from) }
        }
        dirtyBuckets.clear(); dirtyStarts.clear(); dirtyItems.clear()
        whole = false
    }

    /**
     * Место на карте не меньше нынешнего на хосте. Начала и концы наборов — заново (true: их заливает [flush] целиком); пул
     * шагов и номеров — новым местом с копией прежнего на самой карте.
     */
    private fun ensure(): Boolean {
        var bucketsMoved = false
        if (buckets > dBucketCap) {
            cu.free(dGroup); cu.free(dGroupEnd)
            dBucketCap = room(buckets); dGroup = cu.alloc(4L * dBucketCap); dGroupEnd = cu.alloc(4L * dBucketCap)
            bucketsMoved = true
        }
        if (steps && starts.size > dStartsCap) { dStarts = grown(dStarts, dStartsCap, room(starts.size)); dStartsCap = room(starts.size) }
        if (items.size > dItemsCap) { dItems = grown(dItems, dItemsCap, room(items.size)); dItemsCap = room(items.size) }
        if (!steps && dStarts == 0L) { dStartsCap = 1; dStarts = cu.alloc(4L) }
        return bucketsMoved
    }

    /** Новое место на карте под [cap] чисел с копией прежних [oldCap] из [old] (на самой карте); прежнее освобождается. */
    private fun grown(old: Long, oldCap: Int, cap: Int): Long {
        val p = cu.alloc(4L * cap)
        if (old != 0L) {
            if (oldCap > 0) { cu.copy(p, old, 4L * oldCap); cu.streamSync(0L) }
            cu.free(old)
        }
        return p
    }

    fun free() {
        cu.free(dGroup); cu.free(dGroupEnd); cu.free(dStarts); cu.free(dItems)
        dGroup = 0L; dGroupEnd = 0L; dStarts = 0L; dItems = 0L; dBucketCap = 0; dStartsCap = 0; dItemsCap = 0
        whole = true
    }

    private companion object {
        /** Запас места: на четверть и ещё немного — набор, которому добавился шаг или номер, остаётся на месте. */
        fun room(n: Int): Int = n + n / 4 + 4
        /** Ёмкость набора, у которого места ещё нет (после сдвига наборов, [shiftBuckets]). */
        const val UNPLACED = -1
    }
}
