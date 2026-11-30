package io.github.some_example_name.physics

/** Плотные сегменты постоянных ограничений. 12 байт/элемент: горячий ID,
 * холодные обратный индекс и владелец. После разрыва остаётся дырка до конца
 * тика; пакуются только затронутые блоки. Сам проход — счётный цикл без next[id].
 *
 * ДОПИСЫВАНИЕ (задача «без пересборок мира», 28.11.2026): новое тело получает свои наборы, а их сегменты ложатся в
 * конец [items] ([appendSegments]); сегменты старых наборов не трогаются. Сегменты наборов не обязаны лежать подряд в
 * порядке номеров набора — обход читает набор от start[b]. Наборы швов сдвигаются на число новых блоков
 * ([shiftBuckets]), как их номера при полной сборке.
 */
class DenseBlockIndex(capacity: Int, blocks: Int, donor: DenseBlockIndex? = null) {
    var start = IntArray(blocks); private set
    var count = IntArray(blocks); private set
    var liveCount = IntArray(blocks); private set
    // ДОНОР (перенос блоков при уплотнении, BlockTransfer.kt, 30.11.2026): индекс прежней раскладки отдаёт свои массивы по
    // номерам, а не новые заводятся: владельцы и места — сразу, заполненные как у нового (перенос их не читает), записи — как
    // есть (перенос дочитывает их до finishBuild, а пишет их только finishBuild). Раскраску — нет: adoptColors читает её у
    // прежнего, а участки прежних наборов лежат не по порядку номеров (дописанные тела кладут свои в конец, наборы швов при
    // этом сдвигаются в номерах), и сдвиг в общем массиве затёр бы ещё не прочитанное (оракул поймал). Прежний индекс после
    // переноса не читается. На телефоне выделение этих массивов на весь мир и первая запись в них стоили дороже заполнения.
    var items: IntArray = donor?.items?.takeIf { it.size >= capacity } ?: IntArray(capacity); private set
    var owner: IntArray = donor?.owner?.takeIf { it.size >= capacity }?.also { java.util.Arrays.fill(it, -1) } ?: IntArray(capacity) { -1 }; private set
    private var position: IntArray = donor?.position?.takeIf { it.size >= capacity }?.also { java.util.Arrays.fill(it, -1) } ?: IntArray(capacity) { -1 }
    private var dirty = BooleanArray(blocks)
    private var dirtyBlocks = IntArray(blocks)
    private var dirtyCount = 0
    /** Конец занятой части [items]: за ним — место под сегменты дописанных наборов. */
    private var itemsEnd = 0
    /**
     * Версия набора: растёт на любой смене его состава или порядка (и на смене номера набора при сдвиге швов). Для
     * выгрузки на карту (CUDA): планы шагов пересобираются только у наборов, чья версия сменилась. На счёт не влияет.
     */
    var bucketVersion = IntArray(blocks); private set

    // ПОРЯДОК ПО ЦВЕТАМ (закон с 27.11, BodyState.colorOrderOn, ColorOrder.kt): живые номера блока, переложенные по цветам, — в той
    // же раскладке, что items (сегмент блока с start[b]), их число — colorCount[b]. Пересобираются лениво, при первом
    // обходе после правки блока; блок обходит один воркер, поэтому гонки нет. При COLOR_ORDER=0 массив пустой.
    var colorItems = IntArray(0); private set
    var colorCount = IntArray(blocks); private set
    private var colorStale = BooleanArray(blocks) { true }

    /**
     * Порядок по цветам включён ([enableColors]) — отдельным признаком, а не непустым [colorItems]: у набора без единого
     * элемента (первое тело мира — верёвка, треугольников нет) массив пуст и при включённом порядке, и тело с
     * треугольниками, дописанное потом, оставалось без места под раскраску — решатель падал в coloredAreas на первом тике
     * (стенды prim/rope12-vs-disc6, xgeo/thin/rope20; 29.11.2026). Полная сборка заводила место заново на каждом теле.
     */
    var colorsOn = false; private set

    /** Место под порядок по цветам. Только при сборке раскладки, в одном потоке. */
    fun enableColors() { colorsOn = true; if (colorItems.size != items.size) colorItems = IntArray(items.size); colorStale.fill(true) }
    fun colorStale(block: Int): Boolean = colorStale[block]
    fun colorDone(block: Int, live: Int) { colorCount[block] = live; colorStale[block] = false }

    /**
     * Раскраска набора [block], перенесённая при уплотнении мира (BlockTransfer.kt): [m] номеров [src] с [srcFrom],
     * переведённых картой [map]. Только после [finishBuild] и [enableColors], когда набор — ровно эти номера по этой
     * карте в том же порядке: раскраска — функция порядка набора и общих частиц, перенумерация её не меняет.
     */
    fun adoptColors(block: Int, src: IntArray, srcFrom: Int, m: Int, map: IntArray) {
        val dst = colorItems; val from = start[block]
        lengthsBeforeLoop(dst.size or src.size or map.size)
        for (k in 0 until m) dst[from + k] = map[src[srcFrom + k]]
        colorCount[block] = m; colorStale[block] = false
    }

    fun clear() {
        owner.fill(-1); position.fill(-1); count.fill(0); liveCount.fill(0)
        dirty.fill(false); dirtyCount = 0; colorStale.fill(true); itemsEnd = 0
    }

    /** Только построение/reset, до finishBuild(). В рантайме новые связи не создаются. */
    fun add(id: Int, block: Int) { owner[id] = block }

    fun finishBuild(order: IntArray? = null) {
        count.fill(0)
        for (b in owner) if (b >= 0) count[b]++
        var offset = 0
        for (b in count.indices) { start[b] = offset; offset += count[b]; count[b] = 0 }
        itemsEnd = offset
        // [order] — план обхода (DistanceSweepOrder); блоки связей сейчас строятся без него, см.
        // initializeConstraintBlocks. Отбор в блок не меняет относительный порядок ограничений одной частицы.
        for (slot in 0 until (order?.size ?: owner.size)) {
            val id = order?.get(slot) ?: slot
            val b = owner[id]
            if (b < 0) continue
            val dst = start[b] + count[b]++
            items[dst] = id; position[id] = dst
        }
        count.copyInto(liveCount)
        colorStale.fill(true)
        for (b in bucketVersion.indices) bucketVersion[b]++
    }

    /**
     * Наборы швов [oldSeam, oldBuckets) — на [delta] номеров дальше (перед ними встали новые блоки), всего наборов —
     * [newBuckets]; новые наборы пусты. Владельцы элементов швов переписываются: O(элементов швов).
     */
    fun shiftBuckets(oldSeam: Int, oldBuckets: Int, delta: Int, newBuckets: Int) {
        val s = start.copyOf(newBuckets); val c = count.copyOf(newBuckets); val l = liveCount.copyOf(newBuckets)
        val cc = colorCount.copyOf(newBuckets); val d = dirty.copyOf(newBuckets); val st = colorStale.copyOf(newBuckets)
        val v = bucketVersion.copyOf(newBuckets)
        // Сверху вниз: место b + delta уже освобождено ходом прежнего набора, поэтому перекрытие безопасно.
        if (delta > 0) for (b in oldBuckets - 1 downTo oldSeam) {
            s[b + delta] = s[b]; c[b + delta] = c[b]; l[b + delta] = l[b]; cc[b + delta] = cc[b]
            d[b + delta] = d[b]; st[b + delta] = st[b]; v[b + delta] = v[b] + 1
            s[b] = 0; c[b] = 0; l[b] = 0; cc[b] = 0; d[b] = false; st[b] = true; v[b]++
            for (slot in s[b + delta] until s[b + delta] + c[b + delta]) { val id = items[slot]; if (id >= 0) owner[id] = b + delta }
        }
        // Новые наборы швов в хвосте — пустые, раскраска с нуля.
        for (b in oldBuckets + delta until newBuckets) { st[b] = true; v[b]++ }
        start = s; count = c; liveCount = l; colorCount = cc; dirty = d; colorStale = st; bucketVersion = v
        if (dirtyBlocks.size < newBuckets) dirtyBlocks = dirtyBlocks.copyOf(newBuckets)
        for (k in 0 until dirtyCount) if (dirtyBlocks[k] >= oldSeam) dirtyBlocks[k] += delta
    }

    /** Ёмкость по номерам элементов до [capacity]. */
    fun growItems(capacity: Int) {
        if (owner.size >= capacity) return
        val old = owner.size
        owner = owner.copyOf(capacity).also { java.util.Arrays.fill(it, old, capacity, -1) }
        position = position.copyOf(capacity).also { java.util.Arrays.fill(it, old, capacity, -1) }
        if (items.size < capacity) items = items.copyOf(capacity)
        if (colorsOn && colorItems.size < items.size) colorItems = colorItems.copyOf(items.size)
    }

    /**
     * Сегменты элементов [fromId, toId) — все они в новых наборах (owner задан add): новые блоки [blockFrom, blockTo) и
     * новые наборы швов [seamFrom, seamTo). Сегменты — в конец занятой части, элементы в порядке номеров: так их
     * положила бы полная сборка внутри набора.
     */
    fun appendSegments(fromId: Int, toId: Int, blockFrom: Int, blockTo: Int, seamFrom: Int, seamTo: Int) {
        for (id in fromId until toId) { val b = owner[id]; if (b >= 0) count[b]++ }
        var offset = itemsEnd
        for (b in blockFrom until blockTo) { start[b] = offset; offset += count[b]; count[b] = 0 }
        for (b in seamFrom until seamTo) { start[b] = offset; offset += count[b]; count[b] = 0 }
        if (offset > items.size) items = items.copyOf(maxOf(offset, items.size * 2))
        if (colorsOn && colorItems.size < items.size) colorItems = colorItems.copyOf(items.size)
        itemsEnd = offset
        for (id in fromId until toId) {
            val b = owner[id]
            if (b < 0) continue
            val dst = start[b] + count[b]++
            items[dst] = id; position[id] = dst
        }
        for (b in blockFrom until blockTo) { liveCount[b] = count[b]; colorStale[b] = true; bucketVersion[b]++ }
        for (b in seamFrom until seamTo) { liveCount[b] = count[b]; colorStale[b] = true; bucketVersion[b]++ }
    }

    fun remove(id: Int) {
        val b = owner[id]
        if (b < 0) return
        items[position[id]] = -1; position[id] = -1; owner[id] = -1; liveCount[b]--
        colorStale[b] = true; bucketVersion[b]++
        if (!dirty[b]) { dirty[b] = true; dirtyBlocks[dirtyCount++] = b }
    }

    /** Меняется рабочий ID при существующей упаковке SoA, порядок блока прежний. */
    fun move(from: Int, to: Int) {
        if (from == to) return
        remove(to)
        val b = owner[from]
        if (b < 0) return
        val slot = position[from]
        items[slot] = to; owner[to] = b; position[to] = slot
        owner[from] = -1; position[from] = -1
        colorStale[b] = true; bucketVersion[b]++
    }

    /**
     * [move] номеров [from, from + len) на [to, to + len) по возрастанию — перенумерация списков без смены порядка
     * (BodyState.relabelPackDeferred, 29.11.2026). Те же действия в том же порядке, что поштучные вызовы; массивы — в
     * локальных до цикла (ArrayHeaders.kt): поштучный вызов на телефоне читал заголовки массивов на каждом номере.
     */
    fun moveRun(from: Int, to: Int, len: Int) {
        if (from == to) return
        val owner = owner; val position = position; val items = items
        val colorStale = colorStale; val bucketVersion = bucketVersion
        lengthsBeforeLoop(owner.size or position.size or items.size or colorStale.size or bucketVersion.size)
        for (j in 0 until len) {
            val f = from + j; val t = to + j
            if (owner[t] >= 0) remove(t)
            val b = owner[f]
            if (b < 0) continue
            val slot = position[f]
            items[slot] = t; owner[t] = b; position[t] = slot
            owner[f] = -1; position[f] = -1
            colorStale[b] = true; bucketVersion[b]++
        }
    }

    fun packDirty() {
        for (k in 0 until dirtyCount) {
            val b = dirtyBlocks[k]
            var write = start[b]
            val end = write + count[b]
            for (read in write until end) {
                val id = items[read]
                if (id >= 0) { items[write] = id; position[id] = write++ }
            }
            count[b] = write - start[b]; dirty[b] = false; bucketVersion[b]++
        }
        dirtyCount = 0
    }
}
