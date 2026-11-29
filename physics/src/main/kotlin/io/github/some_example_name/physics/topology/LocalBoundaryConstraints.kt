package io.github.some_example_name.physics

import kotlin.math.sqrt

/**
 * Плотный список пар с принадлежностью вершине: заменить её ограничения можно за её степень.
 * [vertexInBlock] — ядро пары читает и вершину (створка у новорождённой считает угол при ней, находка 30): пара идёт в
 * блок решателя, только если в нём все три клетки, иначе — в швы. Иначе вершину из блока той же чётности мог бы в
 * тот же миг двигать другой воркер, и итог зависел бы от числа воркеров.
 */
class VertexPairs(n: Int, private val vertexInBlock: Boolean = false, capacity: Int = n) {
    internal var blockLayout: ConstraintBlocks? = null
    internal var blockIndex: BlockIndex? = null
    private var head = IntArray(maxOf(capacity, n)) { -1 }

    /** Клеток мира: [head] — с запасом ёмкости (Capacity.kt), живая длина — эта. */
    private var cells = n

    /** Мир дописал тело: новые клетки без пар. Массив растёт в полтора раза и изредка (29.11.2026). */
    internal fun grow(n: Int) {
        head = head.atLeast(grownCapacity(head.size, n)); java.util.Arrays.fill(head, cells, n, -1)
        cells = n
    }
    /** Вершина пары: у створки — клетка, при которой угол между голыми связями к a и b. */
    var owner = IntArray(maxOf(n, 16)); private set
    private var next = IntArray(owner.size)
    private var prev = IntArray(owner.size)
    var a = IntArray(owner.size); private set
    var b = IntArray(owner.size); private set
    var rest = FloatArray(owner.size); private set
    var count = 0; private set

    fun clear(v: Int) {
        while (head[v] >= 0) {
            val slot = head[v]
            blockIndex?.remove(slot)
            unlink(slot)
            val last = --count
            if (slot == last) continue
            blockIndex?.move(last, slot)
            a[slot] = a[last]; b[slot] = b[last]; rest[slot] = rest[last]
            owner[slot] = owner[last]; next[slot] = next[last]; prev[slot] = prev[last]
            if (prev[slot] < 0) head[owner[slot]] = slot else next[prev[slot]] = slot
            if (next[slot] >= 0) prev[next[slot]] = slot
        }
    }

    private fun unlink(slot: Int) {
        if (prev[slot] < 0) head[owner[slot]] = next[slot] else next[prev[slot]] = next[slot]
        if (next[slot] >= 0) prev[next[slot]] = prev[slot]
    }

    fun add(v: Int, i: Int, j: Int, body: BodyDefinition) {
        if (i == j) return
        if (count == a.size) {
            val cap = a.size * 2
            a = a.copyOf(cap); b = b.copyOf(cap); rest = rest.copyOf(cap)
            owner = owner.copyOf(cap); next = next.copyOf(cap); prev = prev.copyOf(cap)
        }
        val dx = (body.x[i] - body.x[j]).toFloat(); val dy = (body.y[i] - body.y[j]).toFloat()
        a[count] = i; b[count] = j; rest[count] = sqrt(dx * dx + dy * dy)
        owner[count] = v; prev[count] = -1; next[count] = head[v]
        if (head[v] >= 0) prev[head[v]] = count
        blockIndex?.add(count, if (vertexInBlock) blockLayout!!.blockOf(i, j, v) else blockLayout!!.blockOf(i, j))
        head[v] = count++
    }
}

/** Контур, изгиб и лоскуты обновляются на месте; полного обхода связей при разрыве нет. */
class LocalBoundaryConstraints(
    private var body: BodyDefinition,
    private val topology: BakedTopology,
    private var boneOf: IntArray,
    /** Ёмкость по ребру и по клетке (не меньше живых): уплотнение передаёт прежнюю, см. Capacity.kt. */
    edgeCapacity: Int = topology.edgeCount,
    cellCapacity: Int = body.count,
) {
    private val edgeCap = maxOf(edgeCapacity, topology.edgeCount)
    var a = IntArray(edgeCap); private set
    var b = IntArray(edgeCap); private set
    var opposite = IntArray(edgeCap); private set
    // 1 байт/ребро: знак стороны ткани считается при изменении топологии,
    // чтобы горячий проход не читал координаты покоя (~300 КБ на сетку 100k).
    var orientation = ByteArray(edgeCap); private set
    private var edgeAt = IntArray(edgeCap)
    private var slotOf = IntArray(edgeCap) { -1 }
    var count = 0; private set
    /** Те же рёбра по блокам решателя — для ориентации со спящими. См. solveBoundaryOrientationAwake. */
    internal var blockLayout: ConstraintBlocks? = null
    internal var blockIndex: BlockIndex? = null
    val bend = VertexPairs(body.count, capacity = cellCapacity)
    val flap = VertexPairs(body.count, vertexInBlock = true, capacity = cellCapacity)
    private var neighbors = IntArray(maxOf(cellCapacity, body.count))

    /**
     * Мир дописал тело: места рёбер — по новому числу рёбер (новые свободны), пары
     * вершин — по новому числу клеток. Порядок прежних рёбер контура, изгиба и
     * лоскутов не меняется; новые вершины добавит updateVertex. Раскладку по блокам
     * отключить до дописывания: блоки новых частиц ещё не построены.
     */
    internal fun grow(body: BodyDefinition, boneOf: IntArray) {
        this.body = body; this.boneOf = boneOf
        val m = topology.edgeCount
        // ЗАПАС ЁМКОСТИ (Capacity.kt, 29.11.2026): массивы по ребру растут в полтора раза и изредка; новые рёбра — вне
        // контура (slotOf = −1), как у копии прежде. Места контура [0, count) не трогаются.
        val cap = grownCapacity(slotOf.size, m)
        a = a.atLeast(cap); b = b.atLeast(cap); opposite = opposite.atLeast(cap)
        orientation = orientation.atLeast(cap); edgeAt = edgeAt.atLeast(cap)
        slotOf = slotOf.atLeast(cap); java.util.Arrays.fill(slotOf, edges, m, -1)
        edges = m
        bend.grow(body.count); flap.grow(body.count)
        // Черновик соседей вершины (updateVertex пишет его до чтения): прежде — заново на весь мир.
        neighbors = neighbors.atLeast(grownCapacity(neighbors.size, body.count))
    }

    /** Рёбер мира: [slotOf] — с запасом ёмкости, живая длина — эта. */
    private var edges = topology.edgeCount

    /** Отключить раскладку по блокам: дописывание тела перестраивает блоки заново. */
    internal fun detachBlocks() {
        blockLayout = null; blockIndex = null
        bend.blockLayout = null; bend.blockIndex = null
        flap.blockLayout = null; flap.blockIndex = null
    }

    fun updateEdge(e: Int) {
        val slot = slotOf[e]
        if (topology.edgeDead[e] || topology.triUse[e] > 1) {
            if (slot < 0) return
            blockIndex?.remove(slot)
            val last = --count
            blockIndex?.move(last, slot)
            a[slot] = a[last]; b[slot] = b[last]; opposite[slot] = opposite[last]
            orientation[slot] = orientation[last]
            edgeAt[slot] = edgeAt[last]; slotOf[edgeAt[slot]] = slot
            slotOf[e] = -1
        } else {
            val dst = if (slot >= 0) slot else count++
            a[dst] = topology.edgeU(e); b[dst] = topology.edgeV(e)
            opposite[dst] = topology.opposite(e); edgeAt[dst] = e; slotOf[e] = dst
            val i = a[dst]; val j = b[dst]; val c = opposite[dst]
            orientation[dst] = if (c < 0) 0 else {
                val area = (body.x[j] - body.x[i]).toFloat() * (body.y[c] - body.y[i]) -
                    (body.y[j] - body.y[i]).toFloat() * (body.x[c] - body.x[i])
                if (area > 0.0f) 1 else if (area < 0.0f) -1 else 0
            }
            val layout = blockLayout
            if (layout != null) { blockIndex!!.remove(dst); blockIndex!!.add(dst, blockOfSlot(dst, layout)) }
        }
    }

    internal fun blockOfSlot(k: Int, layout: ConstraintBlocks): Int {
        val c = opposite[k]
        return if (c < 0) layout.blockOf(a[k], b[k]) else layout.blockOf(a[k], b[k], c)
    }

    fun updateVertex(v: Int) {
        bend.clear(v); flap.clear(v)
        var nb0 = -1; var nb1 = -1; var degree = 0; var bare = 0
        for (s in topology.vertStart[v] until topology.vertStart[v + 1]) {
            val e = topology.vertEdge[s]
            updateEdge(e)
            if (topology.edgeDead[e]) continue
            val u = topology.vertOther[s]
            val use = topology.triUse[e]
            if (use <= 1) {
                if (degree == 0) nb0 = u else if (degree == 1) nb1 = u
                degree++
            }
            if (use == 0 && (boneOf[v] < 0 || boneOf[v] != boneOf[u])) neighbors[bare++] = u
        }
        if (degree == 2) bend.add(v, nb0, nb1, body)
        for (p in 0 until bare) for (q in p + 1 until bare) flap.add(v, neighbors[p], neighbors[q], body)
    }
}
