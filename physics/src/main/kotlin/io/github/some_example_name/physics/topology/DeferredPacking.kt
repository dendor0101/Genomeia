package io.github.some_example_name.physics

/**
 * ЧИСТАЯ ПЕРЕНУМЕРАЦИЯ РАБОЧИХ СПИСКОВ (задача «без пересборок мира», 28.11.2026).
 *
 * Упаковка по месту (rebuildAfterTear) оставляет в списках мёртвые записи, которые полная упаковка выбросила бы на
 * своём тике: рёбра edgeSettled и треугольники triSettled. Здесь они выбрасываются сдвигом, а всё остальное едет с
 * записью значениями — без того, что полная упаковка меняет в поведении (structureVersion, сброс linkTorn, порядок
 * списка пределов контура). После этого номера связей и треугольников те же, что в прежней раскладке.
 *
 * Нужна перед дописыванием тела, которое застанет погибших с прошлой упаковки: полная пересборка блоков кладёт их
 * записи снова (см. BodyState.blocksHoldDead), и снимать их потом будет сдвиг полной упаковки — по номерам. Стоит
 * O(мира), поэтому только тогда.
 */
/**
 * ХВОСТ СВЯЗЕЙ ПРЕЖНЕЙ РАСКЛАДКИ — на тике, где полная упаковка выбросила бы [gone] записей (28.11.2026).
 *
 * Прежний список — наши записи без отмеченных edgeSettled (погибших с прошлых упаковок), его длина c1. Полная упаковка
 * сдвинула бы живых вниз, а места [c1 − gone, c1) остались бы со значениями тех, кто стоял там до сдвига, — последних
 * gone записей того списка, на этот тик. Новое тело наследует эти места: conHold (выдержка пластики), conGrowAge,
 * conFiberC2 — копией прежнего массива, без записи своих значений. Здесь они запоминаются, restoreTailCons кладёт их
 * на место при сдвиге. Зовётся ДО того, как погибшие этого тика отмечены. Стоит O(gone) плюс пропуск отмеченных среди
 * них; хвост из одних отмеченных пропускается один раз (tailConEnd).
 *
 * Пока массивы conHold, conGrowAge и conFiberC2 покрывают весь список (иначе упаковка полная, см. auxListsShort),
 * значение записи в прежней раскладке едет с ней, поэтому его можно взять у той же записи здесь.
 */
internal fun BodyState.recordTailCons(gone: Int) {
    if (gone == 0) return
    if (deferredDeadCons == 0) { tailConTop = conCount; tailConN = 0; tailConEnd = conCount }
    val es = edgeSettled
    while (tailConEnd > 0 && conEdge[tailConEnd - 1] < es.size && es[conEdge[tailConEnd - 1]]) tailConEnd--
    val need = tailConN + gone
    if (tailConHold.size < need) {
        val cap = grownCapacity(tailConHold.size, need)
        tailConHold = tailConHold.copyOf(cap); tailConGrowAge = tailConGrowAge.copyOf(cap); tailConFiber = tailConFiber.copyOf(cap)
    }
    var c = tailConEnd - 1
    var left = gone
    while (left > 0) {
        val e = conEdge[c]
        if (e >= es.size || !es[e]) {
            val q = tailConN++
            tailConHold[q] = if (c < conHold.size) conHold[c] else 0
            tailConGrowAge[q] = if (c < conGrowAge.size) conGrowAge[c] else 0
            // Волокна ещё нет: место, заведённое потом, ensureFiberSize ставит в 1 («не посчитано»).
            tailConFiber[q] = if (c < conFiberC2.size) conFiberC2[c] else 1f
            left--
        }
        c--
    }
}

/** Места хвоста связей [tailConTop − tailConN, tailConTop) — значениями прежней раскладки (после сдвига к её длине). */
internal fun BodyState.restoreTailCons() {
    for (q in 0 until tailConN) {
        val p = tailConTop - 1 - q
        if (p < conHold.size) conHold[p] = tailConHold[q]
        if (p < conGrowAge.size) conGrowAge[p] = tailConGrowAge[q]
        if (p < conFiberC2.size) conFiberC2[p] = tailConFiber[q]
    }
    tailConN = 0
}

/** То же у треугольников: наследуется triHold (triInverted прежняя упаковка гасит целиком — compactTriangles). */
internal fun BodyState.recordTailTris(gone: Int) {
    if (gone == 0) return
    if (deferredDeadTris == 0) { tailTriTop = triCount; tailTriN = 0; tailTriEnd = triCount }
    val ts = triSettled
    while (tailTriEnd > 0 && triId[tailTriEnd - 1] < ts.size && ts[triId[tailTriEnd - 1]]) tailTriEnd--
    val need = tailTriN + gone
    if (tailTriHold.size < need) tailTriHold = tailTriHold.copyOf(grownCapacity(tailTriHold.size, need))
    var t = tailTriEnd - 1
    var left = gone
    while (left > 0) {
        val id = triId[t]
        if (id >= ts.size || !ts[id]) { tailTriHold[tailTriN++] = if (t < triHold.size) triHold[t] else 0; left-- }
        t--
    }
}

internal fun BodyState.restoreTailTris() {
    for (q in 0 until tailTriN) {
        val p = tailTriTop - 1 - q
        if (p < triHold.size) triHold[p] = tailTriHold[q]
    }
    tailTriN = 0
}

/**
 * Массивы связей по номеру записи короче списка — так бывает после нового тела, пока не родится клетка (conGrowTarget,
 * conGrowAge растут при рождении, conFiberC2 — при задании волокна). Прежняя упаковка переносит запись из-за их длины
 * ниже её без копии, и запись берёт значение прежнего хозяина места; повторить это может только она сама. Отложенных
 * записей в этом окне нет: новое тело снимает их перенумерацией.
 */
internal fun BodyState.auxListsShort(): Boolean =
    (conGrowTarget.isNotEmpty() && conGrowTarget.size < conCount) ||
        (conGrowAge.isNotEmpty() && conGrowAge.size < conCount) ||
        (conFiberC2.isNotEmpty() && conFiberC2.size < conCount)

/** Связей погибших рёбер очереди разрывов (цепочки conOfEdge ещё целы). */
internal fun BodyState.queuedDeadCons(nd: Int): Int {
    var gone = 0
    for (k in 0 until nd) { var c = conOfEdge[tearQueue[k]]; while (c >= 0) { gone++; c = conNextForEdge[c] } }
    return gone
}

internal fun BodyState.relabelPackDeferred() {
    if (deferredDeadCons == 0 && deferredDeadTris == 0) return
    val es = edgeSettled
    // 1. Полный список связей (по ходу тика его не читают; нужен сборкам мира и снимку).
    run {
        var m = 0
        for (k in 0 until lnkCount) {
            val e = lnkEdge[k]
            if (e < es.size && es[e]) continue
            if (m != k) { lnkA[m] = lnkA[k]; lnkB[m] = lnkB[k]; lnkEdge[m] = e }
            m++
        }
        lnkCount = m
    }
    // 2. Треугольники. triInverted едет с записью (полная упаковка его гасит — здесь поведение не трогаем).
    if (deferredDeadTris > 0) {
        val ts = triSettled
        var m = 0
        for (k in 0 until triCount) {
            val id = triId[k]
            if (id < ts.size && ts[id]) continue
            if (m != k) {
                constraintBlocks?.moveTriangle(k, m, id)
                triA[m] = triA[k]; triB[m] = triB[k]; triC[m] = triC[k]
                if (triHold.size > k) triHold[m] = triHold[k]
                triRestArea2[m] = triRestArea2[k]; triMuscle[m] = triMuscle[k]; triId[m] = id
                triCellScale[m] = triCellScale[k]; triSoftness[m] = triSoftness[k]; triInverted[m] = triInverted[k]
            }
            m++
        }
        // Хвост — как у прежней раскладки: triInverted там погашен (compactTriangles), triHold — с тиков упаковок.
        java.util.Arrays.fill(triInverted, m, triCount, false)
        triCount = m
        restoreTailTris()
        constraintBlocks?.areas?.packDirty()
    }
    // 3. Связи решателя: номер c → newIndex[c]; пометки, граница и сухожилие едут значениями.
    if (deferredDeadCons > 0) {
        if (relabelIndex.size < conCount) relabelIndex = IntArray(grownCapacity(relabelIndex.size, conCount))
        val newIndex = relabelIndex
        var m = 0
        for (c in 0 until conCount) {
            val e = conEdge[c]
            if (e < es.size && es[e]) { newIndex[c] = -1; continue }
            if (m != c) {
                constraintBlocks?.moveConstraint(c, m)
                conA[m] = conA[c]; conB[m] = conB[c]; conRest[m] = conRest[c]; conDead[m] = conDead[c]
                if (conHold.size > c) conHold[m] = conHold[c]
                conMuscle[m] = conMuscle[c]; conEdge[m] = e; conCellScale[m] = conCellScale[c]; conSoftness[m] = conSoftness[c]
                if (conFiberC2.size > c) conFiberC2[m] = conFiberC2[c]
                if (conGrowTarget.size > c) conGrowTarget[m] = conGrowTarget[c]
                if (conGrowAge.size > c) conGrowAge[m] = conGrowAge[c]
                linkTorn[m] = linkTorn[c]; conBoundary[m] = conBoundary[c]; conTendon[m] = conTendon[c]
                // Цепочка ребра — те же связи в том же порядке, с новыми номерами (29.11.2026): голова — старшая связь
                // ребра, ссылка — на предыдущую. Ребро гибнет целиком, поэтому у живой связи вся цепочка живая, а
                // предыдущая уже перенумерована (номер меньше). Прежде — полная сборка цепочек по всем связям мира.
                val nx = conNextForEdge[c]
                conNextForEdge[m] = if (nx < 0) -1 else newIndex[nx]
                if (conOfEdge[e] == c) conOfEdge[e] = m
            }
            newIndex[c] = m
            m++
        }
        // Хвост — свободные места, как после полной упаковки: следующее тело займёт их со своей целью дорастания.
        if (conGrowTarget.size > m) java.util.Arrays.fill(conGrowTarget, m, minOf(conCount, conGrowTarget.size), 0.0f)
        conCount = m
        restoreTailCons()
        constraintBlocks?.links?.packDirty()
        // Цепочки связей ребра уже в том виде, что строит полная упаковка: в порядке номеров, новые номера (выше).
        boundaryLinkLimits.remap(newIndex)
        var q = 0
        for (k in 0 until tornMarkN) { val c = newIndex[tornMarks[k]]; if (c >= 0) tornMarks[q++] = c }
        tornMarkN = q
    }
    deferredDeadCons = 0; deferredDeadTris = 0
}
