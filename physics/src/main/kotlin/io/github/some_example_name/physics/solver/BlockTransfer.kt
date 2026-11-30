package io.github.some_example_name.physics

/**
 * БЛОКИ РЕШАТЕЛЯ ПРИ УПЛОТНЕНИИ — ПЕРЕНОСОМ (задача «без пересборок мира», шаг 3, 30.11.2026). Закон «всё локально»
 * (решение автора 29.11): уплотнение — перенумерация, а не сборка заново. Полная сборка (initializeConstraintBlocks)
 * обходила граф мира ради кусков тел, клала каждую связь и треугольник в набор по блокам их частиц (случайные чтения по
 * миру) и сбрасывала раскраску всех наборов — в следующем шаге она считалась заново: S24 Ultra 30k — 5.5 мс в вызове и
 * ~13 мс в следующем шаге, A21s — ~37 мс в вызове.
 *
 * Почему перенос даёт раскладку полной сборки. Удаляются тела целиком, а тело лежит в мире подряд (дописывается в конец,
 * уплотнение порядок хранит). Блоки устроены так: кусок тела из нескольких клеток (связная часть запечённого графа,
 * bakedBodies) всегда начинает свой блок и режется по CONSTRAINT_BLOCK_SIZE с начала своего прогона, а подряд идущие
 * одиночки (частицы без рёбер: стенки, свободные частицы) делят общий блок. Поэтому у оставшихся тел блоки кусков из
 * нескольких клеток — те же частицы и те же разрезы, со сдвигом номеров; меняются только блоки одиночек: удалённое тело
 * между двумя пулами одиночек полная сборка склеила бы. Разбиение нового мира считается правилом сборки (конструктор
 * ConstraintBlocks), а куски — без обхода графа: у частицы с рёбрами кусок — прогон её прежнего блока (bodyRunOf, свой
 * на кусок), у одиночки — свой. Ограничений у одиночек нет (у каждой связи и треугольника частицы с рёбрами), поэтому
 * записи переезжают из прежнего набора в набор с новым номером, номера — по картам уплотнения, порядок — прежний.
 *
 * Отличие от полной сборки — только там, где она нормализовала историю: связи, выключенные по ходу (внутри включённой
 * кости — activateBone, снятые временные связи роста), из блоков вынуты при выключении, а сборка клала все записи
 * списка, и выключенные тоже (решатель их пропускает по conDead, но они занимали цвет). Перенос оставляет живой мир как
 * есть. Состав живых записей и порядок каждого набора — как у сборки: BlockTransferOracleTest.
 *
 * РАСКРАСКА ПЕРЕНОСИТСЯ. Раскраска набора (ColorOrder.kt) — функция порядка его записей и общих у них частиц, а не самих
 * номеров: перенумерация, сохраняющая порядок, даёт ту же раскраску с новыми номерами. Перенос раскраски — если набор
 * был раскрашен (не правился с раскраски), получил записи ровно одного прежнего набора и ни одной не потерял.
 *
 * Изгибы, створки и места контура — по контуру, который переезжает в порядке сборки с нуля
 * (LocalBoundaryConstraints.compactFrom): их наборы — правилом сборки по новым номерам мест (раскраска — заново).
 */
internal class CompactMaps(
    /** Блоки решателя до уплотнения (в прежних номерах). */
    val blocks: ConstraintBlocks,
    /** Новый номер частицы или −1 (удалённая); частиц до уплотнения — [nOld]. */
    val pNew: IntArray, val nOld: Int,
    /** Новый номер связи рабочего списка ([conNew]) и треугольника ([triNew]) или −1. */
    val conNew: IntArray, val triNew: IntArray,
    /** Новый номер кости или −1. */
    val bNew: IntArray,
    /** Новый номер ребра топологии или −1 (контур, LocalBoundaryConstraints.compactFrom). */
    val eNew: IntArray,
)

/** Части переноса блоков для разбора времени (BodyState.dbgBlockTransferNs, EventCostBench; 30.11.2026). */
val DBG_BLOCK_TRANSFER_PARTS = arrayOf("куски и разбиение", "наборы", "связи", "площади", "пределы и раздача",
    "раскраска", "кости", "контур, бодрствующие, один поток")

internal fun BodyState.transferConstraintBlocks(old: ConstraintBlocks, maps: CompactMaps) {
    var lapT = System.nanoTime()
    fun lap(k: Int) { val now = System.nanoTime(); dbgBlockTransferNs[k] = now - lapT; lapT = now }
    if (wallHits.capacity != rigidBones.size) wallHits = BoneWallHits(rigidBones.size)
    val pNew = maps.pNew; val nOld = maps.nOld
    val vs = baked.vertStart
    // Куски нового мира — номера по первой частице, как у обхода bakedBodies.
    val piece = IntArray(n)
    val runPiece = IntArray(old.bodyRuns) { -1 }
    var labels = 0
    val oldBlock = old.particleBlock; val oldRun = old.bodyRunOf
    lengthsBeforeLoop(pNew.size or piece.size or vs.size or oldBlock.size or oldRun.size or runPiece.size)
    for (i in 0 until nOld) {
        val j = pNew[i]
        if (j < 0) continue
        if (vs[j + 1] == vs[j]) { piece[j] = labels++; continue }
        val r = oldRun[oldBlock[i]]
        if (runPiece[r] < 0) runPiece[r] = labels++
        piece[j] = runPiece[r]
    }
    // Пределы контура — из прежних списков до новой раскладки: их массивы она забирает себе (донор, ниже).
    val conNew = maps.conNew
    var limitN = 0
    var limitIds = IntArray(64); var limitFrom = IntArray(64)
    for (ob in 0 until old.buckets) {
        var c = old.limits.head[ob]
        while (c >= 0) {
            if (limitN == limitIds.size) { limitIds = limitIds.copyOf(limitN * 2); limitFrom = limitFrom.copyOf(limitN * 2) }
            limitIds[limitN] = c; limitFrom[limitN] = ob; limitN++
            c = old.limits.next[c]
        }
    }
    // Новая раскладка забирает массивы прежней по номерам (donor): прежняя после этого не читается, кроме того, что
    // перенос читает до перезаписи (записи и раскраска связей и площадей — см. DenseBlockIndex, разбиение — выше).
    val layout = ConstraintBlocks(n, piece, CONSTRAINT_BLOCK_SIZE,
        maxOf(conCount, body.linkCount), maxOf(triCount, body.triCount), rigidBones.size, donor = old).also { constraintBlocks = it }
    lap(0)

    // Набор нового мира для прежнего: блок куска из нескольких клеток — его блок, набор швов — набор швов его куска.
    // Блоки одиночек и удалённых — −1 (ограничений одиночек нет; кость одиночки ставится правилом сборки ниже).
    val map = IntArray(old.buckets) { -1 }
    for (ob in 0 until old.blockCount) {
        val j0 = pNew[old.firstParticle[ob]]
        if (j0 < 0 || vs[j0 + 1] == vs[j0]) continue
        val nb = layout.particleBlock[j0]
        map[ob] = nb
        map[old.seamBucket[ob]] = layout.seamBucket[nb]
    }
    lap(1)

    val colorsOn = colorOrderOn
    val linkSrc = moveDense(old.links, layout.links, map, maps.conNew, layout.buckets, colorsOn)
    lap(2)
    val areaSrc = moveDense(old.areas, layout.areas, map, maps.triNew, layout.buckets, colorsOn)
    for (t in 0 until triCount) layout.triangleSlot[triId[t]] = t
    lap(3)
    // Пределы контура — по прежним наборам (собраны выше); добавленные по ходу не по порядку выравнивает сортировка, как у сборки.
    for (k in 0 until limitN) {
        val nb = map[limitFrom[k]]
        if (nb < 0) continue
        val c = limitIds[k]
        val c2 = if (c < conNew.size) conNew[c] else -1
        if (c2 >= 0) layout.limits.add(c2, nb)
    }
    layout.limits.sortUnsorted()
    layout.buildDispatchOrder()
    lap(4)
    if (colorsOn) {
        layout.enableColors(n)
        for (nb in 0 until layout.buckets) {
            val lo = linkSrc[nb]
            if (lo >= 0) layout.links.adoptColors(nb, old.links.colorItems, old.links.start[lo], old.links.colorCount[lo], conNew)
            val ao = areaSrc[nb]
            if (ao >= 0) layout.areas.adoptColors(nb, old.areas.colorItems, old.areas.start[ao], old.areas.colorCount[ao], maps.triNew)
        }
    }
    lap(5)
    // Кости: по прежним наборам; у одиночки (её блок мог склеиться с соседним) — правилом сборки.
    val bNew = maps.bNew
    for (ob in 0 until old.buckets) {
        var b = old.bones.head[ob]
        while (b >= 0) {
            val b2 = bNew[b]
            if (b2 >= 0) { val nb = map[ob]; if (nb >= 0) layout.bones.add(b2, nb) else placeBoneInBlocks(b2, layout) }
            b = old.bones.next[b]
        }
    }
    layout.bones.sortUnsorted()
    lap(6)
    // Контур перенесён в порядке сборки с нуля (rebuildDerived) — его наборы как у сборки.
    for (c in 0 until bendCount) layout.bends.add(c, layout.blockOf(bendA[c], bendB[c]))
    for (i in 0 until n) if (!sleep.isAsleep(organismOf[i])) layout.awake[layout.particleBlock[i]]++
    for (c in 0 until flapCount) layout.flaps.add(c, layout.blockOf(flapA[c], flapB[c], flapV[c]))
    localBoundary.bend.blockLayout = layout; localBoundary.bend.blockIndex = layout.bends
    localBoundary.flap.blockLayout = layout; localBoundary.flap.blockIndex = layout.flaps
    for (k in 0 until localBoundary.count) layout.edges.add(k, localBoundary.blockOfSlot(k, layout))
    localBoundary.blockLayout = layout; localBoundary.blockIndex = layout.edges
    // «В один поток» — свойство куска (его блоков и рёбер), а блоки куска те же со сдвигом номеров: переносится.
    var serial = 0
    for (ob in 0 until old.blockCount) { val nb = map[ob]; if (nb >= 0 && old.serialBlock[ob]) layout.serialBlock[nb] = true }
    for (b in 0 until layout.blockCount) if (layout.serialBlock[b]) serial++
    layout.serialBlocks = serial
    // Черновики воркеров по размерам этой топологии: после сброса собрать заново.
    parallelPhysicsState = null
    lap(7)
}

/**
 * Записи плотного индекса [from] — в [to] по карте наборов [map] и номеров [ids], в порядке прежних наборов; раскладка —
 * finishBuild (наборы подряд, внутри — по номерам: у живого мира они и так по возрастанию). Возвращает для каждого
 * нового набора прежний, чью раскраску можно перенести, или −1.
 */
private fun moveDense(from: DenseBlockIndex, to: DenseBlockIndex, map: IntArray, ids: IntArray, buckets: Int,
                      colorsOn: Boolean): IntArray {
    val src = IntArray(buckets) { -1 }
    val items = from.items
    for (ob in 0 until map.size) {
        val nb = map[ob]
        if (nb < 0) continue
        val s0 = from.start[ob]; val s1 = s0 + from.count[ob]
        var kept = 0; var lost = false; var last = -1; var ordered = true
        for (s in s0 until s1) {
            val c = items[s]
            if (c < 0) continue
            val c2 = if (c < ids.size) ids[c] else -1
            if (c2 < 0) { lost = true; continue }
            to.add(c2, nb); kept++
            if (c2 <= last) ordered = false
            last = c2
        }
        if (kept == 0) continue
        val whole = colorsOn && from.colorsOn && !lost && ordered && !from.colorStale(ob) && from.colorCount[ob] == kept
        src[nb] = if (src[nb] == -1 && whole) ob else -2
    }
    to.finishBuild()
    for (b in 0 until buckets) if (src[b] < 0) src[b] = -1
    return src
}
