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

    /**
     * МИР УПЛОТНЁН (перенос, шаг 3 «без пересборок мира», 30.11.2026): пары оставшихся клеток — в новых номерах ([pNew];
     * клеток было [nOld], стало [nNew]) и в порядке сборки с нуля (updateVertex по возрастанию клеток): по клетке-вершине, у
     * клетки — в порядке добавления (её список обратный: add кладёт в голову). Ёмкость прежняя; места за числом пар не
     * читаются (остатки там — как у живой структуры после clear). Блоки отключены: раскладку переносит уплотнение
     * (BlockTransfer.kt).
     */
    internal fun compactFrom(pNew: IntArray, nOld: Int, nNew: Int) {
        val m0 = count
        val order = IntArray(m0)
        var m = 0
        for (v in 0 until nOld) {
            if (pNew[v] < 0) continue
            val from = m
            var s = head[v]
            while (s >= 0) { order[m++] = s; s = next[s] }
            var i = from; var j = m - 1
            while (i < j) { val t = order[i]; order[i] = order[j]; order[j] = t; i++; j-- }
        }
        val na = IntArray(m); val nb = IntArray(m); val no = IntArray(m); val nr = FloatArray(m)
        for (s in 0 until m) { val k = order[s]; na[s] = pNew[a[k]]; nb[s] = pNew[b[k]]; no[s] = pNew[owner[k]]; nr[s] = rest[k] }
        java.util.Arrays.fill(head, 0, maxOf(nOld, cells), -1)
        for (s in 0 until m) {
            a[s] = na[s]; b[s] = nb[s]; owner[s] = no[s]; rest[s] = nr[s]
            val v = no[s]
            prev[s] = -1; next[s] = head[v]
            if (head[v] >= 0) prev[head[v]] = s
            head[v] = s
        }
        count = m; cells = nNew
        blockLayout = null; blockIndex = null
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
    private var topology: BakedTopology,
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

    /**
     * МИР УПЛОТНЁН (перенос, шаг 3 «без пересборок мира», 30.11.2026; закон «всё локально» — уплотнение лишь
     * перенумерация): места контура, изгибы и створки оставшихся тел остаются, номера клеток и рёбер в них — новые ([pNew],
     * [eNew]; клеток было [nOld]), [topology] и [body] — уплотнённые. Порядок — тот, что дала бы сборка с нуля (updateVertex
     * по возрастанию клеток): место контура — по возрастанию номера ребра (ребро получает место у меньшей своей клетки, её
     * рёбра идут по возрастанию номера: ключи рёбер упорядочены), изгибы и створки — по клетке-вершине
     * ([VertexPairs.compactFrom]). Живой порядок помнит историю (место ушедшего ребра занимает последнее), и у мира, где
     * удалённого тела не было, она другая (CompactCheck сверяет контур поэлементно). Ёмкость прежняя; места за числом мест
     * не читаются (остатки там — как у живой структуры после ухода ребра). Сборка с нуля заводила массивы по рёбрам мира
     * и проходила все клетки (A21s 30k — ~27 мс).
     */
    internal fun compactFrom(topology: BakedTopology, body: BodyDefinition, boneOf: IntArray, pNew: IntArray, nOld: Int,
                             eNew: IntArray) {
        val m0 = count
        val keys = LongArray(m0)
        var m = 0
        for (k in 0 until m0) {
            val e2 = eNew[edgeAt[k]]
            if (e2 >= 0) keys[m++] = (e2.toLong() shl 32) or k.toLong()
        }
        java.util.Arrays.sort(keys, 0, m)
        val na = IntArray(m); val nb = IntArray(m); val no = IntArray(m); val nr = ByteArray(m)
        for (s in 0 until m) {
            val k = keys[s].toInt()
            na[s] = pNew[a[k]]; nb[s] = pNew[b[k]]
            val c = opposite[k]; no[s] = if (c < 0) c else pNew[c]
            nr[s] = orientation[k]
        }
        java.util.Arrays.fill(slotOf, 0, edges, -1)
        for (s in 0 until m) {
            val e2 = (keys[s] ushr 32).toInt()
            a[s] = na[s]; b[s] = nb[s]; opposite[s] = no[s]; orientation[s] = nr[s]; edgeAt[s] = e2; slotOf[e2] = s
        }
        count = m
        this.topology = topology; this.body = body; this.boneOf = boneOf
        edges = topology.edgeCount
        bend.compactFrom(pNew, nOld, body.count); flap.compactFrom(pNew, nOld, body.count)
        detachBlocks()
    }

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

    /**
     * [updateVertex] клеток [v0, v1) дописанного тела по порядку — одним проходом с массивами в локальных (ArrayHeaders.kt;
     * 01.12.2026, A21s: вызов на клетку перечитывал массивы из полей на каждом ребре). Только при отключённых блоках
     * ([detachBlocks], как при дописывании): тогда повторное [updateEdge] ребра пишет в то же место те же числа, и ребро между
     * двумя клетками отрезка обновляется один раз — у меньшей (его первое обновление и даёт место, порядок мест тот же).
     * Мёртвое или внутреннее ребро без места — без вызова (updateEdge сразу вернулся бы). Биты те же.
     */
    internal fun appendVertices(v0: Int, v1: Int) {
        if (DEBUG_CHECKS && blockLayout != null) blocksAttached()
        val t = topology
        val vertStart = t.vertStart; val vertEdge = t.vertEdge; val vertOther = t.vertOther; val edgeDead = t.edgeDead
        val triUse = t.triUse; val slotOf = slotOf; val boneOf = boneOf; val neighbors = neighbors
        lengthsBeforeLoop(vertStart.size or vertEdge.size or vertOther.size or edgeDead.size or triUse.size or slotOf.size or
            boneOf.size or neighbors.size)
        for (v in v0 until v1) {
            bend.clear(v); flap.clear(v)
            var nb0 = -1; var nb1 = -1; var degree = 0; var bare = 0
            for (s in vertStart[v] until vertStart[v + 1]) {
                val e = vertEdge[s]
                val u = vertOther[s]
                val gone = edgeDead[e]
                val use = triUse[e]
                // У меньшей клетки отрезка ребро уже обновлено; updateEdge не меняет ни edgeDead, ни triUse.
                if ((u < v0 || u >= v) && (!(gone || use > 1) || slotOf[e] >= 0)) updateEdge(e)
                if (gone) continue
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

    /** Редкая ветка отдельным методом (JIT): [appendVertices] при подключённых блоках дал бы другой их порядок. */
    private fun blocksAttached(): Nothing =
        throw IllegalStateException("appendVertices: блоки контура подключены — сначала detachBlocks()")
}
