package io.github.some_example_name.physics

/**
 * ЧИСТАЯ ПЕРЕНУМЕРАЦИЯ РАБОЧИХ СПИСКОВ (задача «без пересборок мира», 28.11.2026).
 *
 * Упаковка по месту (rebuildAfterTear) оставляет в списках мёртвые записи, которые полная упаковка выбросила бы на
 * своём тике: рёбра edgeSettled и треугольники triSettled. Здесь они выбрасываются сдвигом, а всё остальное едет с
 * записью значениями — без того, что полная упаковка меняет в поведении (structureVersion, сброс linkTorn, порядок
 * списка пределов контура). После этого номера связей и треугольников те же, что в прежней раскладке.
 *
 * Зовётся перед дописыванием тела, которое застанет погибших с прошлой упаковки: новое тело дописывается за живыми,
 * мёртвые записи не копятся до полной упаковки по доле. Стоит O(списков от первой мёртвой записи), поэтому только тогда.
 * (До нового закона 29.11.2026 она ещё выравнивала раскладку с прежней: там новое тело собирало блоки заново.)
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
 * Значение записи едет с ней, поэтому его можно взять у той же записи здесь; запись за длиной conGrowAge и conFiberC2
 * (они короче списка после нового тела, пока не родится клетка или не задано волокно) берёт значение по умолчанию.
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
 * Кусок [from, from + len) необязательного массива длины [size] — на место [to] (to ≤ from); места, чья запись была за
 * длиной массива, получают значение по умолчанию [default]. Пустой массив не трогается.
 */
private fun moveShortRun(a: ByteArray, size: Int, from: Int, to: Int, len: Int, default: Byte) {
    val h = minOf(len, size - from)
    if (h > 0) System.arraycopy(a, from, a, to, h)
    val f = to + maxOf(h, 0); val e = minOf(to + len, size)
    if (f < e) java.util.Arrays.fill(a, f, e, default)
}

private fun moveShortRun(a: FloatArray, size: Int, from: Int, to: Int, len: Int, default: Float) {
    val h = minOf(len, size - from)
    if (h > 0) System.arraycopy(a, from, a, to, h)
    val f = to + maxOf(h, 0); val e = minOf(to + len, size)
    if (f < e) java.util.Arrays.fill(a, f, e, default)
}

/**
 * Массивы связей по номеру записи короче списка — так бывает после нового тела, пока не родится клетка (conGrowTarget,
 * conGrowAge растут при рождении, conFiberC2 — при задании волокна). Запись из-за их длины при сдвиге получает значение
 * по умолчанию — и в полной упаковке, и в перенумерации (новый закон 29.11.2026); до него полная брала значение
 * прежнего хозяина места, и в этом окне упаковка шла только полной. Теперь — признак окна для оракулов упаковки.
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

/**
 * Сдвиг идёт кусками (29.11.2026): живые записи между двумя мёртвыми едут одним System.arraycopy на массив, поштучно —
 * только то, что зависит от номера (новый номер, цепочка ребра, место в блоках). Прежде каждая запись переписывала
 * по одной три десятка массивов: на Galaxy A21s (30k частиц) перенумерация стоила ~52 мс на новое тело, а цикл по
 * десятку массивов на телефоне выбивает их заголовки друг другом (ArrayHeaders.kt). Итог тот же по построению:
 * записи едут вниз в том же порядке, переносы в блоках — в том же порядке номеров.
 */
internal fun BodyState.relabelPackDeferred() {
    if (deferredDeadCons == 0 && deferredDeadTris == 0) return
    // Номера связей и треугольников за первой мёртвой записью сдвигаются — устройство тика заливает мир целиком
    // (DeviceJournal): перенумерация и так O(мира), заливка ей соразмерна.
    deviceJournal?.everything()
    val es = edgeSettled
    val esN = es.size
    val cb = constraintBlocks
    // 1. Полный список связей (по ходу тика его не читают; нужен сборкам мира и снимку).
    run {
        val lA = lnkA; val lB = lnkB; val lE = lnkEdge
        val count = lnkCount
        lengthsBeforeLoop(lA.size or lB.size or lE.size or es.size)
        var m = 0; var k = 0
        while (k < count) {
            while (k < count) { val e = lE[k]; if (e < esN && es[e]) k++ else break }
            val from = k
            while (k < count) { val e = lE[k]; if (e < esN && es[e]) break else k++ }
            val len = k - from
            if (len > 0 && m != from) {
                System.arraycopy(lA, from, lA, m, len); System.arraycopy(lB, from, lB, m, len)
                System.arraycopy(lE, from, lE, m, len)
            }
            m += len
        }
        lnkCount = m
    }
    // 2. Треугольники. triInverted едет с записью (полная упаковка его гасит — здесь поведение не трогаем).
    if (deferredDeadTris > 0) {
        val ts = triSettled; val tsN = ts.size
        val ids = triId
        val count = triCount
        val holdN = triHold.size
        lengthsBeforeLoop(ids.size or ts.size)
        var m = 0; var k = 0
        while (k < count) {
            // Выбрасываемая запись выходит и из блоков (страховка; погибшие вынимаются при гибели, так что обычно это
            // пустой вызов): иначе запись осталась бы за новой длиной списка, и её номер достался бы треугольнику нового
            // тела. 29.11.2026 так и было с нерождёнными треугольниками дописанного растущего тела, которые ошибочно
            // считались выбывшими (BakedTopology.killTriangle); прятала это полная сборка блоков после перенумерации.
            while (k < count) { val id = ids[k]; if (id < tsN && ts[id]) { cb?.removeTriangle(id); k++ } else break }
            val from = k
            while (k < count) { val id = ids[k]; if (id < tsN && ts[id]) break else k++ }
            val len = k - from
            if (len > 0 && m != from) {
                System.arraycopy(triA, from, triA, m, len); System.arraycopy(triB, from, triB, m, len)
                System.arraycopy(triC, from, triC, m, len)
                moveShortRun(triHold, holdN, from, m, len, 0)
                System.arraycopy(triRestArea2, from, triRestArea2, m, len); System.arraycopy(triMuscle, from, triMuscle, m, len)
                System.arraycopy(ids, from, ids, m, len)
                System.arraycopy(triCellScale, from, triCellScale, m, len); System.arraycopy(triSoftness, from, triSoftness, m, len)
                System.arraycopy(triInverted, from, triInverted, m, len)
                cb?.moveTriangleRun(from, m, len, ids)
            }
            m += len
        }
        // Хвост — как у прежней раскладки: triInverted там погашен (compactTriangles), triHold — с тиков упаковок.
        java.util.Arrays.fill(triInverted, m, triCount, false)
        triCount = m
        restoreTailTris()
        cb?.areas?.packDirty()
    }
    // 3. Связи решателя: номер c → newIndex[c]; пометки, граница и сухожилие едут значениями.
    if (deferredDeadCons > 0) {
        val count = conCount
        if (relabelIndex.size < count) relabelIndex = IntArray(grownCapacity(relabelIndex.size, count))
        val newIndex = relabelIndex
        val cE = conEdge; val next = conNextForEdge; val ofEdge = conOfEdge
        val holdN = conHold.size; val fiberN = conFiberC2.size; val growN = conGrowTarget.size; val ageN = conGrowAge.size
        lengthsBeforeLoop(cE.size or next.size or ofEdge.size or newIndex.size or es.size)
        var m = 0; var c = 0
        while (c < count) {
            // Выбрасываемая связь — и из блоков (связи и пределы), как треугольник выше.
            while (c < count) {
                val e = cE[c]
                if (e < esN && es[e]) { cb?.links?.remove(c); cb?.limits?.remove(c); newIndex[c] = -1; c++ } else break
            }
            val from = c
            while (c < count) { val e = cE[c]; if (e < esN && es[e]) break else c++ }
            val len = c - from
            if (len > 0 && m != from) {
                cb?.moveConstraintRun(from, m, len)
                System.arraycopy(conA, from, conA, m, len); System.arraycopy(conB, from, conB, m, len)
                System.arraycopy(conRest, from, conRest, m, len); System.arraycopy(conDead, from, conDead, m, len)
                System.arraycopy(conMuscle, from, conMuscle, m, len); System.arraycopy(cE, from, cE, m, len)
                System.arraycopy(conCellScale, from, conCellScale, m, len); System.arraycopy(conSoftness, from, conSoftness, m, len)
                System.arraycopy(linkTorn, from, linkTorn, m, len); System.arraycopy(conBoundary, from, conBoundary, m, len)
                System.arraycopy(conTendon, from, conTendon, m, len); System.arraycopy(next, from, next, m, len)
                // Необязательные и короткие массивы — в пределах своей длины; запись из-за длины — со значением по умолчанию.
                moveShortRun(conHold, holdN, from, m, len, 0)
                moveShortRun(conFiberC2, fiberN, from, m, len, 1f)
                moveShortRun(conGrowTarget, growN, from, m, len, 0.0f)
                moveShortRun(conGrowAge, ageN, from, m, len, 0)
                // Цепочка ребра — те же связи в том же порядке, с новыми номерами (29.11.2026): голова — старшая связь
                // ребра, ссылка — на предыдущую. Ребро гибнет целиком, поэтому у живой связи вся цепочка живая, а
                // предыдущая уже перенумерована (номер меньше). Прежде — полная сборка цепочек по всем связям мира.
                for (j in 0 until len) {
                    val p = m + j; val old = from + j
                    newIndex[old] = p
                    val nx = next[p]
                    next[p] = if (nx < 0) -1 else newIndex[nx]
                    val e = cE[p]
                    if (ofEdge[e] == old) ofEdge[e] = p
                }
            } else for (j in 0 until len) newIndex[from + j] = from + j
            m += len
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
