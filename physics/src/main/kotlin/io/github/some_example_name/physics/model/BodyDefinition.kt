package io.github.some_example_name.physics

import java.util.Locale

/** Исходная топология. Массивы принадлежат описанию и после загрузки не изменяются;
 * рабочая топология и пластика живут в BodyState в собственных массивах. */
class BodyDefinition(
    /** Позиции после нормировки в мировые координаты стенда. */
    val x: FloatArray,
    val y: FloatArray,
    val radius: FloatArray,
    val isBone: BooleanArray,
    val isMuscle: BooleanArray,

    /** Связи: пара индексов на связь, подряд. */
    val linkA: IntArray,
    val linkB: IntArray,

    /** Треугольники: тройки индексов, развёрнутые до положительной площади покоя. */
    val triA: IntArray,
    val triB: IntArray,
    val triC: IntArray,
    val triRestArea2: FloatArray,

    /** Связные компоненты костных клеток. Каждая — отдельный кластер shape matching. */
    val boneClusters: Array<IntArray>,

    /** Связные компоненты мышечных клеток. */
    val muscleClusters: Array<IntArray>,

    /** Во сколько раз координаты ужаты при нормировке — нужно, чтобы пересчитать радиусы. */
    val scale: Float,

    /**
     * ВРЕМЕННЫЕ СВЯЗИ РОСТА (topology/TempLinks.kt): у связи l — пары s из linkRetireStart[l] until
     * linkRetireStart[l + 1]: клетка linkRetireCells[2s] и вторая клетка linkRetireCells[2s + 1]. Связь снимается,
     * когда рождена клетка пары (вторая −1 — клетка лежит на связи) или обе клетки пары (связь между ними пересекает
     * эту). Пустой промежуток — связь постоянная; пустой [linkRetireStart] — временных связей у описания нет.
     */
    val linkRetireStart: IntArray = IntArray(0),
    val linkRetireCells: IntArray = IntArray(0),
    /**
     * ЖИВЫЕ ДЛИНЫ (01.12.2026, «новое тело без прохода по миру»). У описания мира массивы бывают длиннее — с запасом
     * ёмкости (appended): частиц [count], связей [linkCount], треугольников [triCount]; места за ними описанию не
     * принадлежат. У описаний тел, которые собирает клиент, длины — размеры массивов, как прежде.
     */
    val count: Int = x.size,
    val linkCount: Int = linkA.size,
    val triCount: Int = triA.size,
) {
    /** Есть ли у описания временные связи роста. */
    val hasTempLinks: Boolean get() = linkRetireStart.isNotEmpty()

    /** Сколько чисел [linkRetireCells] занято: по паре на снимаемую связь. */
    val retireCellCount: Int get() = if (hasTempLinks) 2 * linkRetireStart[linkCount] else 0

    /** Временная ли связь [l] (снимается рождением клетки, которая на неё ложится). */
    fun isTempLink(l: Int): Boolean = linkRetireStart.isNotEmpty() && linkRetireStart[l + 1] > linkRetireStart[l]

    /**
     * Описание для мира, где рождены клетки [born] (null — все): временная связь, которую рождённая клетка уже сняла
     * бы, в мир не идёт вовсе. У взрослого тела временных связей нет, и оно побитово то же, что без них. Описание без
     * временных связей, которые надо выбросить, возвращается как есть.
     */
    fun forBorn(born: BooleanArray?): BodyDefinition {
        if (!hasTempLinks) return this
        val keep = BooleanArray(linkCount) { l ->
            var blocked = false
            for (s in linkRetireStart[l] until linkRetireStart[l + 1]) {
                val c = linkRetireCells[2 * s]; val p = linkRetireCells[2 * s + 1]
                if (born == null || (born[c] && (p < 0 || born[p]))) { blocked = true; break }
            }
            !blocked
        }
        var kept = 0; var temp = 0
        for (l in 0 until linkCount) if (keep[l]) { kept++; if (isTempLink(l)) temp++ }
        if (kept == linkCount) return this
        val la = IntArray(kept); val lb = IntArray(kept)
        val start = if (temp > 0) IntArray(kept + 1) else IntArray(0)
        val cells = ArrayList<Int>()
        var m = 0
        for (l in 0 until linkCount) {
            if (!keep[l]) continue
            la[m] = linkA[l]; lb[m] = linkB[l]
            if (temp > 0) {
                for (s in linkRetireStart[l] until linkRetireStart[l + 1]) { cells.add(linkRetireCells[2 * s]); cells.add(linkRetireCells[2 * s + 1]) }
                start[m + 1] = cells.size / 2
            }
            m++
        }
        return BodyDefinition(x, y, radius, isBone, isMuscle, la, lb, triA, triB, triC, triRestArea2, boneClusters, muscleClusters, scale,
            start, cells.toIntArray(), count = count, triCount = triCount)
    }

    /** Средняя длина связи. Опорный размер: от него считается число подшагов и толщина линий. */
    val meanLinkLength: Float by lazy {
        if (linkCount == 0) return@lazy 1f
        var s = 0f
        for (i in 0 until linkCount) {
            val dx = x[linkA[i]] - x[linkB[i]]
            val dy = y[linkA[i]] - y[linkB[i]]
            s += kotlin.math.sqrt(dx * dx + dy * dy)
        }
        s / linkCount
    }

    /**
     * Этот набор тел и [other] после него: номера частиц other сдвинуты на [count], его
     * связи, треугольники и кластеры — следом за своими. Так мир дописывает тело
     * (BodyState.appendBody): поза покоя мира — склейка поз покоя тел.
     */
    fun concat(other: BodyDefinition): BodyDefinition = joined(other, null)

    /**
     * То же, что [concat], но для описания мира, которое дописывает тела по одному (BodyState.appendBody, 01.12.2026):
     * прежде склейка копировала всё описание мира на каждое новое тело — S24 Ultra 100k: 3.5 мс вызова и ~7 МБ мусора,
     * сборка которого ложилась на шаг после (8–9 сборок мусора за 9 новых тел, +11 мс к шагу). Теперь массивы — с
     * запасом ёмкости, и новое тело пишется на свои места в тех же массивах, если их никто, кроме этого описания, не
     * дописывал (метка [fill] с владельцем [owner] — миром). Прежнее описание видит свои длины, и места за ними оно не
     * читает, поэтому для него ничего не меняется. Иначе — новые массивы с запасом, как при первом дописывании.
     */
    internal fun appended(other: BodyDefinition, owner: Any): BodyDefinition = joined(other, owner)

    /** Описание с массивами точно по живым длинам: это же, если запаса нет (для тех, кто читает размер массива — Rust). */
    internal fun exact(): BodyDefinition {
        val rs = if (hasTempLinks) linkCount + 1 else 0
        if (x.size == count && y.size == count && radius.size == count && isBone.size == count && isMuscle.size == count &&
            linkA.size == linkCount && linkB.size == linkCount && triA.size == triCount && triB.size == triCount &&
            triC.size == triCount && triRestArea2.size == triCount && linkRetireStart.size == rs &&
            linkRetireCells.size == retireCellCount) return this
        return BodyDefinition(x.copyOf(count), y.copyOf(count), radius.copyOf(count), isBone.copyOf(count), isMuscle.copyOf(count),
            linkA.copyOf(linkCount), linkB.copyOf(linkCount), triA.copyOf(triCount), triB.copyOf(triCount), triC.copyOf(triCount),
            triRestArea2.copyOf(triCount), boneClusters, muscleClusters, scale, linkRetireStart.copyOf(rs),
            linkRetireCells.copyOf(retireCellCount))
    }

    /** Сколько записано в массивы, которые описание [appended] делит с прежними, и чей это мир. */
    private class Fill(val owner: Any, var count: Int, var links: Int, var tris: Int, var retireCells: Int)
    private var fill: Fill? = null

    private fun joined(other: BodyDefinition, owner: Any?): BodyDefinition {
        val off = count
        val n = count + other.count; val lc = linkCount + other.linkCount; val tc = triCount + other.triCount
        val temp = hasTempLinks || other.hasTempLinks
        val rc0 = retireCellCount; val rc = rc0 + other.retireCellCount
        val f = fill
        // На месте — только у мира-владельца и только поверх своего же последнего дописывания.
        val own = owner != null && f != null && f.owner === owner &&
            f.count == count && f.links == linkCount && f.tris == triCount && f.retireCells == rc0
        // Склейка для клиента (concat) — точно под размер, как прежде; для мира — с запасом.
        fun cap(have: Int, need: Int) = if (owner == null) need else maxOf(need, have + (have ushr 1), 64)
        fun cat(a: FloatArray, len: Int, b: FloatArray, bLen: Int): FloatArray {
            val r = if (own && a.size >= len + bLen) a else a.copyOf(cap(len, len + bLen))
            System.arraycopy(b, 0, r, len, bLen); return r
        }
        fun cat(a: BooleanArray, len: Int, b: BooleanArray, bLen: Int): BooleanArray {
            val r = if (own && a.size >= len + bLen) a else a.copyOf(cap(len, len + bLen))
            System.arraycopy(b, 0, r, len, bLen); return r
        }
        fun catShift(a: IntArray, len: Int, b: IntArray, bLen: Int): IntArray {
            val r = if (own && a.size >= len + bLen) a else a.copyOf(cap(len, len + bLen))
            for (k in 0 until bLen) r[len + k] = b[k] + off
            return r
        }
        fun clusters(a: Array<IntArray>, b: Array<IntArray>) = Array(a.size + b.size) { k ->
            if (k < a.size) a[k] else IntArray(b[k - a.size].size) { i -> b[k - a.size][i] + off }
        }
        // Временные связи роста: промежутки обоих описаний подряд, клетки второго — со сдвигом. Начала промежутков
        // прежних связей заводятся один раз — когда временные связи появляются в мире впервые (у прежних — пустые).
        var retireStart = IntArray(0); var retireCells = IntArray(0)
        if (temp) {
            retireStart = if (own && hasTempLinks && linkRetireStart.size >= lc + 1) linkRetireStart
                else if (hasTempLinks) linkRetireStart.copyOf(cap(linkCount + 1, lc + 1))
                else IntArray(cap(linkCount + 1, lc + 1))
            retireCells = if (own && hasTempLinks && linkRetireCells.size >= rc) linkRetireCells
                else if (hasTempLinks) linkRetireCells.copyOf(cap(rc0, rc))
                else IntArray(cap(rc0, rc))
            var m = rc0
            for (l in 0 until other.linkCount) {
                if (other.hasTempLinks) for (s in other.linkRetireStart[l] until other.linkRetireStart[l + 1]) {
                    val p = other.linkRetireCells[2 * s + 1]
                    retireCells[m++] = other.linkRetireCells[2 * s] + off; retireCells[m++] = if (p < 0) p else p + off
                }
                retireStart[linkCount + l + 1] = m / 2
            }
        }
        val result = BodyDefinition(
            x = cat(x, count, other.x, other.count), y = cat(y, count, other.y, other.count),
            radius = cat(radius, count, other.radius, other.count),
            isBone = cat(isBone, count, other.isBone, other.count), isMuscle = cat(isMuscle, count, other.isMuscle, other.count),
            linkA = catShift(linkA, linkCount, other.linkA, other.linkCount), linkB = catShift(linkB, linkCount, other.linkB, other.linkCount),
            triA = catShift(triA, triCount, other.triA, other.triCount), triB = catShift(triB, triCount, other.triB, other.triCount),
            triC = catShift(triC, triCount, other.triC, other.triCount),
            triRestArea2 = cat(triRestArea2, triCount, other.triRestArea2, other.triCount),
            boneClusters = clusters(boneClusters, other.boneClusters),
            muscleClusters = clusters(muscleClusters, other.muscleClusters),
            scale = scale,
            linkRetireStart = retireStart, linkRetireCells = retireCells,
            count = n, linkCount = lc, triCount = tc,
        )
        if (owner != null) {
            // Метка общая с прежним описанием, если хоть один массив остался прежним; прежнее описание дописывать на
            // месте больше нельзя (его длины с ней не сходятся).
            val g = if (own) f!! else Fill(owner, 0, 0, 0, 0)
            g.count = n; g.links = lc; g.tris = tc; g.retireCells = rc
            result.fill = g
        }
        return result
    }

    fun describe(): String = String.format(
        Locale.ROOT,
        "cells=%d links=%d triangles=%d (%.2f per cell)  bone=%d in %d clusters  muscle=%d in %d clusters  meanLink=%.4f",
        count, linkCount, triCount, triCount.toFloat() / count.coerceAtLeast(1),
        (0 until count).count { isBone[it] }, boneClusters.size,
        (0 until count).count { isMuscle[it] }, muscleClusters.size,
        meanLinkLength
    )

}
