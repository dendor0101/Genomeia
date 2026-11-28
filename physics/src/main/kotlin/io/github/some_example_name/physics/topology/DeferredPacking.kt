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
        triCount = m
        constraintBlocks?.areas?.packDirty()
    }
    // 3. Связи решателя: номер c → newIndex[c]; пометки, граница и сухожилие едут значениями.
    if (deferredDeadCons > 0) {
        val newIndex = IntArray(conCount)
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
            }
            newIndex[c] = m
            m++
        }
        // Хвост — свободные места, как после полной упаковки: следующее тело займёт их со своей целью дорастания.
        if (conGrowTarget.size > m) java.util.Arrays.fill(conGrowTarget, m, minOf(conCount, conGrowTarget.size), 0.0f)
        conCount = m
        constraintBlocks?.links?.packDirty()
        // Цепочки связей ребра — в порядке номеров, как строит их полная упаковка (тот же порядок, новые номера).
        conOfEdge.fill(-1)
        for (c in 0 until conCount) { conNextForEdge[c] = conOfEdge[conEdge[c]]; conOfEdge[conEdge[c]] = c }
        boundaryLinkLimits.remap(newIndex)
        var q = 0
        for (k in 0 until tornMarkN) { val c = newIndex[tornMarks[k]]; if (c >= 0) tornMarks[q++] = c }
        tornMarkN = q
    }
    deferredDeadCons = 0; deferredDeadTris = 0
}
