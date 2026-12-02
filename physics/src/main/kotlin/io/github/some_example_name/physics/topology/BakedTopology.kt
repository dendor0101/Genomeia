package io.github.some_example_name.physics


/**
 * ЗАПЕЧЁННАЯ ТОПОЛОГИЯ ЦЕЛОГО ТЕЛА: рёбра, треугольники на рёбрах и что из этого ещё живо.
 *
 * ЗАЧЕМ. Разрыв меняет ткань по месту — несколько рёбер и треугольники вокруг них, — а
 * пересборка выводила всё заново из списков: сортировала ключи всех рёбер треугольников,
 * искала каждую связь двоичным поиском среди мёртвых. На ударе она зовётся десятками раз за
 * тик: журнал 15.09 12:17 — 475 пересборок за 767 мс, худший тик 30 пересборок за 79 мс.
 *
 * Всё, что от разрыва не зависит, считается здесь один раз при загрузке: номер ребра у
 * каждой связи, рёбра каждого треугольника, треугольники каждого ребра. Разрыв только гасит
 * ребро и вычитает умершие треугольники из счётчиков их рёбер. Граница тела — рёбра, на
 * которые опирается не больше одного живого треугольника, — читается из счётчика напрямую.
 *
 * РЕБРО — НЕУПОРЯДОЧЕННАЯ ПАРА КЛЕТОК, а не связь. Связей с одной парой в выгрузке может
 * быть несколько, и умирают они вместе: так было и раньше, когда мёртвое искалось по паре.
 * Треугольник, у которого пара вершин не связана вовсе, по этому ребру не умирает никогда —
 * тоже как раньше.
 */
class BakedTopology(private var body: BodyDefinition, build: Boolean = true) {
    // Массивы — var: мир дописывает тела (append). Ссылки на них берутся заново после
    // дописывания, держать их у себя дольше одной стадии нельзя.
    /** Число рёбер — различных пар среди связей выгрузки. */
    var edgeCount = 0; private set
    /** Ребро каждой связи выгрузки, по номеру в body.linkA / body.linkB. */
    var linkEdge = IntArray(0); private set
    private var edgeKeys = LongArray(0)
    /** Рёбра треугольника t выгрузки: 3t, 3t+1, 3t+2 — пары (A,B), (B,C), (C,A); -1 — таких связей нет. */
    var triEdge = IntArray(0); private set
    internal var edgeTriStart = IntArray(1); private set
    internal var edgeTris = IntArray(0); private set
    private var useInit = IntArray(0)
    /** Связи каждой клетки: vertStart[i]..vertStart[i+1] — соседи vertOther и рёбра vertEdge. */
    var vertStart = IntArray(1); private set
    var vertOther = IntArray(0); private set
    var vertEdge = IntArray(0); private set

    var edgeDead = BooleanArray(0); private set
    /**
     * НЕРОЖДЁННОЕ РЕБРО (рост тела, этап A2.4): мертво для контура, организмов и решателя,
     * но рабочие списки при уплотнении его не выбрасывают — клетка родится, и ребро
     * оживёт (revive). Отличает «ещё не выросло» от «порвано навсегда».
     */
    var edgeUnborn = BooleanArray(0); private set
    /** То же для треугольника: умер из-за нерождённой клетки, оживёт с ней. */
    var triUnborn = BooleanArray(0); private set
    /** Жив ли треугольник выгрузки. */
    var triAlive = BooleanArray(0); private set
    /** Счётчик по постоянному номеру треугольника: упаковка рабочих списков его не меняет. */
    internal var invertedTicks = ByteArray(body.triCount); private set
    /** Для кэша отрисовки. Замена массива triAlive при загрузке или уплотнении тоже меняет топологию. */
    var triangleRevision = 0L
        private set
    var liveTriangleCount = body.triCount
        private set
    /**
     * Треугольники, выбывшие из рабочего списка (погиб живой, забыт нерождённый) с прошлого обнуления: номера —
     * goneTriangles[0 until trianglesGone]. По ним упаковка по месту ведёт BodyState.deferredDeadTris и пометки
     * triSettled (задача «без пересборок мира», 28.11.2026).
     */
    internal var trianglesGone = 0
    internal var goneTriangles = IntArray(16); private set
    private fun noteGone(t: Int) {
        if (trianglesGone == goneTriangles.size) goneTriangles = goneTriangles.copyOf(trianglesGone * 2)
        goneTriangles[trianglesGone++] = t
    }
    /** Сколько живых треугольников опирается на ребро: 0 — голая связь, 1 — граница, 2 — внутри ткани. */
    var triUse = IntArray(0); private set

    var dirtyVertices = IntArray(body.count); private set
    private var dirty = BooleanArray(body.count)
    var dirtyCount = 0
        private set
    /** Углы граней у вершины: номер угла равен 3 * треугольник + локальная вершина. */
    var vertexTriangles = IntArray(0); private set
    var vertexTriStart = IntArray(1); private set
    private var restAngles = FloatArray(0)

    internal fun touch(v: Int) {
        if (dirty[v]) return
        dirty[v] = true; dirtyVertices[dirtyCount++] = v
    }

    fun clearDirty() {
        for (k in 0 until dirtyCount) dirty[dirtyVertices[k]] = false
        dirtyCount = 0
    }

    fun surfaceAngle(v: Int): Float = surfaceAngleOf(v, vertexTriStart, vertexTriangles, triAlive, restAngles)

    /** Углы покоя по углам треугольников — для прохода по многим вершинам с массивами в локальных (LocalSurface.updateRange). */
    internal val restAngleArray: FloatArray get() = restAngles

    fun opposite(e: Int): Int {
        if (triUse[e] != 1) return -1
        val t = liveTri(e)
        if (t < 0) return -1
        val u = edgeU(e); val v = edgeV(e)
        val a = body.triA[t]; val b = body.triB[t]; val c = body.triC[t]
        return if (a != u && a != v) a else if (b != u && b != v) b else c
    }

    /**
     * СКОЛЬКО ЖИВЫХ РЁБЕР ОСТАЛОСЬ БЕЗ ЕДИНОГО ТРЕУГОЛЬНИКА.
     *
     * Ровно из таких рёбер и берутся лоскуты (см. buildFlaps в демо). Пока их нет,
     * искать нечего, а поиск шёл проходом по всем связям на каждую пересборку — семь
     * миллисекунд из сорока на тяжёлом прогоне. Счётчик ведётся здесь, потому что
     * только здесь известно, когда у ребра умер последний треугольник.
     */
    var bareEdges = 0
        private set

    init {
        if (build) buildAll()
    }

    private fun buildAll() {
        val n = body.count
        val lc = body.linkCount
        val keys = LongArray(lc) { key(body.linkA[it], body.linkB[it]) }
        val uniq = keys.copyOf()
        uniq.sort()
        var m = 0
        for (k in uniq.indices) if (k == 0 || uniq[k] != uniq[k - 1]) uniq[m++] = uniq[k]
        edgeCount = m
        edgeKeys = uniq.copyOf(m)
        linkEdge = IntArray(lc) { java.util.Arrays.binarySearch(edgeKeys, keys[it]) }

        val tc = body.triCount
        triEdge = IntArray(tc * 3)
        for (t in 0 until tc) {
            val a = body.triA[t]; val b = body.triB[t]; val c = body.triC[t]
            triEdge[3 * t] = edgeIndex(edgeKeys, m, a, b)
            triEdge[3 * t + 1] = edgeIndex(edgeKeys, m, b, c)
            triEdge[3 * t + 2] = edgeIndex(edgeKeys, m, c, a)
        }
        useInit = IntArray(m)
        for (e in triEdge) if (e >= 0) useInit[e]++
        edgeTriStart = IntArray(m + 1)
        for (e in 0 until m) edgeTriStart[e + 1] = edgeTriStart[e] + useInit[e]
        edgeTris = IntArray(edgeTriStart[m])
        run {
            val fill = edgeTriStart.copyOf()
            for (s in triEdge.indices) {
                val e = triEdge[s]
                if (e >= 0) edgeTris[fill[e]++] = s / 3
            }
        }

        val deg = IntArray(n)
        for (e in 0 until m) { deg[(edgeKeys[e] ushr 32).toInt()]++; deg[edgeKeys[e].toInt()]++ }
        vertStart = IntArray(n + 1)
        for (i in 0 until n) vertStart[i + 1] = vertStart[i] + deg[i]
        vertOther = IntArray(vertStart[n]); vertEdge = IntArray(vertStart[n])
        run {
            val fill = vertStart.copyOf()
            for (e in 0 until m) {
                val u = (edgeKeys[e] ushr 32).toInt(); val v = edgeKeys[e].toInt()
                vertOther[fill[u]] = v; vertEdge[fill[u]++] = e
                vertOther[fill[v]] = u; vertEdge[fill[v]++] = e
            }
        }

        vertexTriStart = IntArray(n + 1)
        for (t in 0 until tc) {
            vertexTriStart[body.triA[t] + 1]++
            vertexTriStart[body.triB[t] + 1]++
            vertexTriStart[body.triC[t] + 1]++
        }
        for (v in 0 until n) vertexTriStart[v + 1] += vertexTriStart[v]
        vertexTriangles = IntArray(tc * 3)
        restAngles = FloatArray(tc * 3)
        val fillTri = vertexTriStart.copyOf()
        for (t in 0 until tc) {
            val a = body.triA[t]; val b = body.triB[t]; val c = body.triC[t]
            vertexTriangles[fillTri[a]++] = 3 * t
            vertexTriangles[fillTri[b]++] = 3 * t + 1
            vertexTriangles[fillTri[c]++] = 3 * t + 2
            restAngles[3 * t] = angle(a, b, c)
            restAngles[3 * t + 1] = angle(b, a, c)
            restAngles[3 * t + 2] = angle(c, a, b)
        }

        edgeDead = BooleanArray(m)
        triAlive = BooleanArray(tc) { true }
        triUse = useInit.copyOf()
        for (e in triUse.indices) if (triUse[e] == 0) bareEdges++
    }

    /**
     * ДОПИСАТЬ ТЕЛО: [combined] — прежний набор тел и новое после него; новые частицы —
     * [n0] и дальше, связи — с [l0], треугольники — с [t0]. Те же правила, что в init,
     * только по новому телу: номера частиц нового тела больше всех прежних, поэтому его
     * рёбра в сортированном списке ключей встают после всех прежних, и ни один прежний
     * номер ребра, ни одна прежняя строка смежности не сдвигаются. Состояние прежних
     * рёбер и треугольников (смерть, счётчики) остаётся как было. Стоимость — по телу,
     * плюс копирование массивов при росте.
     */
    internal fun append(combined: BodyDefinition, n0: Int, l0: Int, t0: Int) {
        body = combined
        val n = combined.count; val lc = combined.linkCount; val tc = combined.triCount
        // Ключи — только ради нумерации рёбер (по возрастанию ключа): номер ребра у связи берётся из смежности ниже.
        val uniq = LongArray(lc - l0) { key(combined.linkA[l0 + it], combined.linkB[l0 + it]) }
        uniq.sort()
        var m1 = 0
        for (k in uniq.indices) if (k == 0 || uniq[k] != uniq[k - 1]) uniq[m1++] = uniq[k]
        val m0 = edgeCount; val m = m0 + m1
        check(m1 == 0 || m0 == 0 || uniq[0] > edgeKeys[m0 - 1]) { "новое тело обязано идти после прежних" }
        // ЗАПАС ЁМКОСТИ (Capacity.kt, 29.11.2026): прежде каждый массив копировался точно под новый размер, а начала строк
        // (edgeTriStart, vertStart, vertexTriStart) — ещё раз целиком под счётчики заполнения: проход по миру на каждое
        // новое тело (16 из 88 мс вызова на S24 при 100k). Теперь массивы растут в полтора раза и изредка, места нового
        // тела пишутся явно, счётчики заполнения — только по его рёбрам и частицам (у треугольников и связей нового тела
        // лишь новые частицы и рёбра). Живые длины — edgeCount, число частиц и треугольников описания; поиск ребра —
        // в [0, edgeCount). Признаки нерождённого (edgeUnborn, triUnborn) — точно по длине, как прежде: их размер —
        // признак «заведён» (isUnborn, снимок).
        fun cap(have: Int, need: Int) = grownCapacity(have, need)
        edgeKeys = edgeKeys.atLeast(cap(edgeKeys.size, m)); System.arraycopy(uniq, 0, edgeKeys, m0, m1)
        edgeCount = m

        // СМЕЖНОСТЬ НОВЫХ ВЕРШИН — ДО НОМЕРОВ РЁБЕР У СВЯЗЕЙ И ТРЕУГОЛЬНИКОВ (01.12.2026): номер ребра пары (a, b) нового
        // тела ищется в строке смежности a (степень ~6), а не двоичным поиском по его ключам; номер тот же — ребро у пары
        // одно (ключи без повторов), а строки новых вершин держат только рёбра нового тела. ПК, тела ~950 клеток:
        // «рёбра: топология» 0.50 мс из 2.3 вызова — поиски и сортировка ключей.
        val deg = IntArray(n - n0)
        for (e in m0 until m) { deg[(edgeKeys[e] ushr 32).toInt() - n0]++; deg[edgeKeys[e].toInt() - n0]++ }
        vertStart = vertStart.atLeast(cap(vertStart.size, n + 1))
        for (i in n0 until n) vertStart[i + 1] = vertStart[i] + deg[i - n0]
        vertOther = vertOther.atLeast(cap(vertOther.size, vertStart[n])); vertEdge = vertEdge.atLeast(cap(vertEdge.size, vertStart[n]))
        run {
            val fill = vertStart.copyOfRange(n0, n + 1)
            for (e in m0 until m) {
                val u = (edgeKeys[e] ushr 32).toInt(); val v = edgeKeys[e].toInt()
                vertOther[fill[u - n0]] = v; vertEdge[fill[u - n0]++] = e
                vertOther[fill[v - n0]] = u; vertEdge[fill[v - n0]++] = e
            }
        }

        linkEdge = linkEdge.atLeast(cap(linkEdge.size, lc))
        triEdge = triEdge.atLeast(cap(triEdge.size, tc * 3))
        run {
            val start = vertStart; val other = vertOther; val edge = vertEdge
            val la = combined.linkA; val lb = combined.linkB; val le = linkEdge
            val ta = combined.triA; val tb = combined.triB; val tcc = combined.triC; val te = triEdge
            lengthsBeforeLoop(start.size or other.size or edge.size or la.size or lb.size or le.size or ta.size or tb.size or
                tcc.size or te.size)
            // У связи ребро есть всегда (ключи — из этих же связей).
            for (k in l0 until lc) le[k] = rowEdge(start, other, edge, la[k], lb[k])
            // Вершины треугольников нового тела — только его частицы, значит, и рёбра — только его.
            for (t in t0 until tc) {
                val a = ta[t]; val b = tb[t]; val c = tcc[t]
                te[3 * t] = if (a == b) -1 else rowEdge(start, other, edge, a, b)
                te[3 * t + 1] = if (b == c) -1 else rowEdge(start, other, edge, b, c)
                te[3 * t + 2] = if (c == a) -1 else rowEdge(start, other, edge, c, a)
            }
        }
        useInit = useInit.atLeast(cap(useInit.size, m)); java.util.Arrays.fill(useInit, m0, m, 0)
        for (q in 3 * t0 until 3 * tc) { val e = triEdge[q]; if (e >= 0) useInit[e]++ }
        edgeTriStart = edgeTriStart.atLeast(cap(edgeTriStart.size, m + 1))
        for (e in m0 until m) edgeTriStart[e + 1] = edgeTriStart[e] + useInit[e]
        edgeTris = edgeTris.atLeast(cap(edgeTris.size, edgeTriStart[m]))
        run {
            val fill = edgeTriStart.copyOfRange(m0, m + 1)
            for (q in 3 * t0 until 3 * tc) {
                val e = triEdge[q]
                if (e >= 0) edgeTris[fill[e - m0]++] = q / 3
            }
        }

        vertexTriStart = vertexTriStart.atLeast(cap(vertexTriStart.size, n + 1))
        java.util.Arrays.fill(vertexTriStart, n0 + 1, n + 1, 0)
        for (t in t0 until tc) {
            vertexTriStart[combined.triA[t] + 1]++
            vertexTriStart[combined.triB[t] + 1]++
            vertexTriStart[combined.triC[t] + 1]++
        }
        for (v in n0 until n) vertexTriStart[v + 1] += vertexTriStart[v]
        vertexTriangles = vertexTriangles.atLeast(cap(vertexTriangles.size, tc * 3))
        restAngles = restAngles.atLeast(cap(restAngles.size, tc * 3))
        run {
            val fillTri = vertexTriStart.copyOfRange(n0, n + 1)
            for (t in t0 until tc) {
                val a = combined.triA[t]; val b = combined.triB[t]; val c = combined.triC[t]
                vertexTriangles[fillTri[a - n0]++] = 3 * t
                vertexTriangles[fillTri[b - n0]++] = 3 * t + 1
                vertexTriangles[fillTri[c - n0]++] = 3 * t + 2
            }
        }
        // Углы покоя — своим проходом (тот же угол на тот же угол треугольника): разбор цены нового тела меряет их
        // отдельно (dbgAnglesNs, 01.12.2026) — три acos на треугольник (strictAcos, FdLibm.kt).
        val ta = System.nanoTime()
        for (t in t0 until tc) {
            val a = combined.triA[t]; val b = combined.triB[t]; val c = combined.triC[t]
            restAngles[3 * t] = angle(a, b, c)
            restAngles[3 * t + 1] = angle(b, a, c)
            restAngles[3 * t + 2] = angle(c, a, b)
        }
        dbgAnglesNs = System.nanoTime() - ta

        edgeDead = edgeDead.atLeast(cap(edgeDead.size, m)); java.util.Arrays.fill(edgeDead, m0, m, false)
        // Признаки нерождённого: прежде — точная копия по живой длине на каждое новое тело (их размер — признак «заведён»:
        // после первого нового тела заведены всегда). С 01.12.2026 — с запасом, как всё здесь: «заведён» — «не короче
        // живой длины» (isUnborn, markUnborn), снимок пишет живую длину; место нового тела — «рождено».
        edgeUnborn = edgeUnborn.atLeast(cap(edgeUnborn.size, m)); java.util.Arrays.fill(edgeUnborn, m0, m, false)
        triUnborn = triUnborn.atLeast(cap(triUnborn.size, tc)); java.util.Arrays.fill(triUnborn, t0, tc, false)
        triAlive = triAlive.atLeast(cap(triAlive.size, tc)); java.util.Arrays.fill(triAlive, t0, tc, true)
        invertedTicks = invertedTicks.atLeast(cap(invertedTicks.size, tc)); java.util.Arrays.fill(invertedTicks, t0, tc, 0)
        liveTriangleCount += tc - t0
        triUse = triUse.atLeast(cap(triUse.size, m))
        for (e in m0 until m) { triUse[e] = useInit[e]; if (triUse[e] == 0) bareEdges++ }
        dirtyVertices = dirtyVertices.atLeast(cap(dirtyVertices.size, n))
        dirty = dirty.atLeast(cap(dirty.size, n)); java.util.Arrays.fill(dirty, n0, n, false)
    }

    /**
     * МИР УПЛОТНЁН (WorldCompaction): эта топология (создана с build = false по уплотнённому
     * описанию) заполняется фильтром из [old] — без сортировки ключей и без углов покоя
     * заново: на 100k постройка стоила ~80 мс, фильтр — линейные проходы. Номера частиц
     * уплотнены с сохранением порядка, поэтому оставшиеся рёбра, строки смежности и
     * треугольники идут в прежнем порядке, а результат — ровно тот, что дала бы постройка
     * по новому описанию (CompactCheck сверяет). Изменяемое — смерть и нерождённость
     * рёбер и треугольников, счётчики инверсии, живые треугольники на рёбрах — переезжает.
     * [pNew], [eNew], [tNew] — новые номера частиц, рёбер, треугольников (-1 — выброшены);
     * [linkKept] — оставшиеся связи описания.
     */
    internal fun compactFrom(old: BakedTopology, pNew: IntArray, eNew: IntArray, tNew: IntArray, linkKept: BooleanArray) {
        val n = body.count; val tc = body.triCount
        // КУСКАМИ (29.11.2026): удалённые тела целиком, а рёбра, треугольники и строки вершин идут по телам подряд — у
        // оставшихся это несколько кусков (KeptRuns). Значения без номеров едут System.arraycopy, номера переводятся
        // коротким проходом по одному массиву, начала строк — по длинам прежних строк в порядке кусков. Прежде — поштучный
        // проход с картой номеров по каждому массиву (A21s 30k: «топология» ~44 мс на уплотнение). Итог тот же.
        val er = KeptRuns().also { it.ofMap(eNew, old.edgeCount) }
        val m = er.kept
        edgeCount = m
        // ЁМКОСТЬ ПРЕЖНЕЙ ТОПОЛОГИИ (Capacity.kt, 29.11.2026): иначе первое новое тело после уплотнения копировало бы все
        // массивы заново. Живые длины те же; признаки нерождённого — точно, как прежде (их размер — признак «заведён»).
        fun cap(old: Int, need: Int) = maxOf(old, need)
        edgeKeys = LongArray(cap(old.edgeKeys.size, m)); useInit = IntArray(cap(old.useInit.size, m))
        triUse = IntArray(cap(old.triUse.size, m)); edgeDead = BooleanArray(cap(old.edgeDead.size, m))
        edgeUnborn = BooleanArray(if (old.edgeUnborn.size >= old.edgeCount) m else 0)
        edgeTriStart = IntArray(cap(old.edgeTriStart.size, m + 1))
        er.copyWithin(old.useInit, old.edgeCount, useInit); er.copyWithin(old.triUse, old.edgeCount, triUse)
        er.copyWithin(old.edgeDead, old.edgeCount, edgeDead)
        if (edgeUnborn.isNotEmpty()) er.copyWithin(old.edgeUnborn, old.edgeCount, edgeUnborn)
        run {
            val oldKeys = old.edgeKeys; val oldStart = old.edgeTriStart; val keys = edgeKeys; val start = edgeTriStart
            lengthsBeforeLoop(oldKeys.size or oldStart.size or keys.size or start.size or pNew.size)
            for (r in 0 until er.count) {
                val f = er.runFrom(r); val t = er.runTo(r)
                for (j in 0 until er.runLen(r)) {
                    val e = f + j; val k = t + j
                    val oldKey = oldKeys[e]
                    keys[k] = key(pNew[(oldKey ushr 32).toInt()], pNew[oldKey.toInt()])
                    start[k + 1] = start[k] + (oldStart[e + 1] - oldStart[e])
                }
            }
        }
        edgeTris = IntArray(cap(old.edgeTris.size, edgeTriStart[m]))
        run {
            // Строки треугольников оставшихся рёбер куска лежат подряд и в прежнем массиве.
            val oldStart = old.edgeTriStart; val oldTris = old.edgeTris; val tris = edgeTris
            lengthsBeforeLoop(oldStart.size or oldTris.size or tris.size or tNew.size)
            for (r in 0 until er.count) {
                val f = er.runFrom(r); val src = oldStart[f]; val dst = edgeTriStart[er.runTo(r)]
                val len = oldStart[f + er.runLen(r)] - src
                for (s in 0 until len) tris[dst + s] = tNew[oldTris[src + s]]
            }
        }
        linkEdge = IntArray(cap(old.linkEdge.size, body.linkCount))
        run { var l = 0; for (o in linkKept.indices) if (linkKept[o]) linkEdge[l++] = eNew[old.linkEdge[o]] }
        triEdge = IntArray(cap(old.triEdge.size, tc * 3)); restAngles = FloatArray(cap(old.restAngles.size, tc * 3))
        triAlive = BooleanArray(cap(old.triAlive.size, tc)); invertedTicks = ByteArray(cap(old.invertedTicks.size, tc))
        triUnborn = BooleanArray(if (old.triUnborn.size >= old.body.triCount) tc else 0)
        val tr = KeptRuns().also { it.ofMap(tNew, old.body.triCount) }
        tr.copyWithin(old.triAlive, old.body.triCount, triAlive); tr.copyWithin(old.invertedTicks, old.body.triCount, invertedTicks)
        if (triUnborn.isNotEmpty()) tr.copyWithin(old.triUnborn, old.body.triCount, triUnborn)
        run {
            // Три места на треугольник: углы покоя — кусками, рёбра — по новым номерам.
            val oldEdge = old.triEdge; val edge = triEdge
            lengthsBeforeLoop(oldEdge.size or edge.size or eNew.size)
            for (r in 0 until tr.count) {
                val f = 3 * tr.runFrom(r); val t = 3 * tr.runTo(r); val l = 3 * tr.runLen(r)
                System.arraycopy(old.restAngles, f, restAngles, t, l)
                for (j in 0 until l) { val e = oldEdge[f + j]; edge[t + j] = if (e < 0) -1 else eNew[e] }
            }
        }
        vertStart = IntArray(cap(old.vertStart.size, n + 1)); vertexTriStart = IntArray(cap(old.vertexTriStart.size, n + 1))
        val vr = KeptRuns().also { it.ofMap(pNew, old.body.count) }
        run {
            val oldVS = old.vertStart; val oldVTS = old.vertexTriStart; val vs = vertStart; val vts = vertexTriStart
            lengthsBeforeLoop(oldVS.size or oldVTS.size or vs.size or vts.size)
            for (r in 0 until vr.count) {
                val f = vr.runFrom(r); val t = vr.runTo(r)
                for (j in 0 until vr.runLen(r)) {
                    val i = f + j; val k = t + j
                    vs[k + 1] = vs[k] + (oldVS[i + 1] - oldVS[i])
                    vts[k + 1] = vts[k] + (oldVTS[i + 1] - oldVTS[i])
                }
            }
        }
        vertOther = IntArray(cap(old.vertOther.size, vertStart[n])); vertEdge = IntArray(cap(old.vertEdge.size, vertStart[n]))
        vertexTriangles = IntArray(cap(old.vertexTriangles.size, vertexTriStart[n]))
        run {
            // Строки оставшихся вершин куска лежат подряд и в прежних массивах.
            val oldVS = old.vertStart; val oldOther = old.vertOther; val oldEdge = old.vertEdge
            val other = vertOther; val edge = vertEdge
            lengthsBeforeLoop(oldVS.size or oldOther.size or oldEdge.size or other.size or edge.size or pNew.size or eNew.size)
            for (r in 0 until vr.count) {
                val f = vr.runFrom(r); val src = oldVS[f]; val dst = vertStart[vr.runTo(r)]
                val len = oldVS[f + vr.runLen(r)] - src
                for (s in 0 until len) other[dst + s] = pNew[oldOther[src + s]]
                for (s in 0 until len) edge[dst + s] = eNew[oldEdge[src + s]]
            }
            val oldVTS = old.vertexTriStart; val oldCorners = old.vertexTriangles; val corners = vertexTriangles
            lengthsBeforeLoop(oldVTS.size or oldCorners.size or corners.size or tNew.size)
            for (r in 0 until vr.count) {
                val f = vr.runFrom(r); val src = oldVTS[f]; val dst = vertexTriStart[vr.runTo(r)]
                val len = oldVTS[f + vr.runLen(r)] - src
                for (s in 0 until len) { val corner = oldCorners[src + s]; corners[dst + s] = 3 * tNew[corner / 3] + corner % 3 }
            }
        }
        liveTriangleCount = 0
        for (k in 0 until tc) if (triAlive[k]) liveTriangleCount++
        bareEdges = 0
        for (k in 0 until m) if (!edgeDead[k] && triUse[k] == 0) bareEdges++
        dirtyVertices = IntArray(cap(old.dirtyVertices.size, n)); dirty = BooleanArray(cap(old.dirty.size, n)); dirtyCount = 0
    }

    /** Изменяемое состояние в снимок мира (WorldSnapshot): структура выводится из описания. */
    internal fun writeState(out: java.io.DataOutput) {
        out.writeBooleans(edgeDead, edgeCount); out.writeInts(triUse, edgeCount)
        // Признаки нерождённого — живой длиной (с 01.12.2026 у них запас ёмкости, как у прочих массивов топологии).
        out.writeBooleans(edgeUnborn, liveLength(edgeUnborn.size, edgeCount))
        out.writeBooleans(triAlive, body.triCount); out.writeBytes(invertedTicks, body.triCount)
        out.writeBooleans(triUnborn, liveLength(triUnborn.size, body.triCount))
    }

    /** Состояние из снимка поверх топологии, построенной по тому же описанию. */
    internal fun readState(input: java.io.DataInput) {
        edgeDead = input.readBooleans(edgeCount); triUse = input.readInts(edgeCount)
        edgeUnborn = input.readBooleans(0)
        triAlive = input.readBooleans(body.triCount); invertedTicks = input.readBytes(body.triCount)
        triUnborn = input.readBooleans(0)
        check(edgeDead.size == edgeCount && triAlive.size == body.triCount) { "снимок не от этого описания" }
        liveTriangleCount = 0
        for (t in 0 until body.triCount) if (triAlive[t]) liveTriangleCount++
        bareEdges = 0
        for (e in 0 until edgeCount) if (!edgeDead[e] && triUse[e] == 0) bareEdges++
        clearDirty()
    }

    /** Ребро [e] не рождено: гаснет вместе со своими треугольниками, помечается к оживлению. */
    internal fun markUnborn(e: Int) {
        if (edgeUnborn.size < edgeCount) edgeUnborn = edgeUnborn.copyOf(edgeCount)
        if (triUnborn.size < body.triCount) triUnborn = triUnborn.copyOf(body.triCount)
        if (edgeDead[e]) return
        for (s in edgeTriStart[e] until edgeTriStart[e + 1]) {
            val t = edgeTris[s]
            if (triAlive[t]) triUnborn[t] = true
        }
        kill(e)
        edgeUnborn[e] = true
    }

    internal fun isUnborn(e: Int): Boolean = e < edgeUnborn.size && edgeUnborn[e]
    internal fun isTriUnborn(t: Int): Boolean = t < triUnborn.size && triUnborn[t]

    /** Нерождённое ребро или треугольник больше не родится (тело удалено, ребро порвано): просто мёртв. */
    internal fun forgetUnborn(e: Int) { if (isUnborn(e)) edgeUnborn[e] = false }
    internal fun forgetTriUnborn(t: Int) { if (isTriUnborn(t)) { triUnborn[t] = false; noteGone(t) } }

    /** Оживить нерождённое ребро (обе клетки родились). false — ребро не было нерождённым. */
    internal fun revive(e: Int): Boolean {
        if (e >= edgeUnborn.size || !edgeUnborn[e]) return false
        edgeUnborn[e] = false
        edgeDead[e] = false
        if (triUse[e] == 0) bareEdges++
        touch(edgeU(e)); touch(edgeV(e))
        return true
    }

    /** Оживить нерождённый треугольник, если все его рёбра живы. */
    internal fun reviveTriangle(t: Int): Boolean {
        if (t >= triUnborn.size || !triUnborn[t]) return false
        for (k in 0..2) { val e = triEdge[3 * t + k]; if (e >= 0 && edgeDead[e]) return false }
        triUnborn[t] = false
        triAlive[t] = true
        triangleRevision++
        liveTriangleCount++
        touch(body.triA[t]); touch(body.triB[t]); touch(body.triC[t])
        for (k in 0..2) {
            val e = triEdge[3 * t + k]
            if (e >= 0 && triUse[e]++ == 0 && !edgeDead[e]) bareEdges--
        }
        return true
    }

    /** Топология снова целая. */
    fun restore() {
        clearDirty()
        // Живые длины — edgeCount и число треугольников описания: массивы с запасом ёмкости (Capacity.kt).
        val tc = body.triCount
        java.util.Arrays.fill(edgeDead, 0, edgeCount, false)
        edgeUnborn.fill(false); triUnborn.fill(false)
        java.util.Arrays.fill(triAlive, 0, tc, true)
        triangleRevision++
        java.util.Arrays.fill(invertedTicks, 0, tc, 0)
        liveTriangleCount = tc
        trianglesGone = 0
        useInit.copyInto(triUse, 0, 0, edgeCount)
        bareEdges = 0
        for (e in 0 until edgeCount) if (triUse[e] == 0) bareEdges++
    }

    /**
     * Погасить ребро. Треугольники на нём умирают, счётчики их рёбер уменьшаются.
     * false — ребро уже было мёртвым.
     */
    fun kill(e: Int): Boolean {
        if (edgeDead[e]) return false
        if (triUse[e] == 0) bareEdges--
        edgeDead[e] = true
        touch(edgeU(e)); touch(edgeV(e))
        for (s in edgeTriStart[e] until edgeTriStart[e + 1]) {
            killTriangle(edgeTris[s])
        }
        return true
    }

    /** Удалить только площадь ткани, сохранив её клетки и связи. */
    internal fun killTriangle(t: Int): Boolean {
        if (!triAlive[t]) return false
        triAlive[t] = false
        // Нерождённый (markUnborn гасит ребро нового тела у неродившейся клетки) из рабочего списка не выбывает: клетка
        // родится, и он оживёт (compactTriangles его держит). В выбывшие его записывать нельзя: упаковка по месту
        // отметила бы его выброшенным, и перенумерация перед новым телом выбросила бы живой потом треугольник (найдено
        // 29.11.2026 повтором записи, когда упаковка после нового тела перестала быть полной).
        if (!isTriUnborn(t)) noteGone(t)
        triangleRevision++
        invertedTicks[t] = 0
        liveTriangleCount--
        touch(body.triA[t]); touch(body.triB[t]); touch(body.triC[t])
        for (k in 0..2) {
            val e = triEdge[3 * t + k]
            if (e >= 0 && --triUse[e] == 0 && !edgeDead[e]) bareEdges++
        }
        return true
    }

    /**
     * ЕДИНСТВЕННЫЙ ЖИВОЙ ТРЕУГОЛЬНИК НА РЕБРЕ, или -1, если их нет или больше одного
     * живого не нужно различать. Нужен ВНЕШНЕЙ НОРМАЛИ КОНТУРА: у граничного ребра
     * треугольник один, и его третья вершина лежит ВНУТРИ тела — значит направление
     * «наружу» определяется локально, без обхода контура и без знания его намотки.
     */
    fun liveTri(e: Int): Int {
        for (s in edgeTriStart[e] until edgeTriStart[e + 1]) {
            val t = edgeTris[s]
            if (triAlive[t]) return t
        }
        return -1
    }

    /** Меньшая клетка ребра. */
    fun edgeU(e: Int): Int = (edgeKeys[e] ushr 32).toInt()

    /** Большая клетка ребра. */
    fun edgeV(e: Int): Int = edgeKeys[e].toInt()

    /** Ребро пары клеток или -1. Степень клетки мала, поиск линейный. */
    fun edgeOf(i: Int, j: Int): Int {
        for (s in vertStart[i] until vertStart[i + 1]) if (vertOther[s] == j) return vertEdge[s]
        return -1
    }

    /**
     * Угол покоя угла [corner] (3 · треугольник описания + вершина: 0 — A, 1 — B, 2 — C). Та же формула и те же входы, что
     * у BodyState.angleAt, — побитово тот же угол (зонды нового тела берут его отсюда, а не считают acos второй раз).
     */
    internal fun restAngle(corner: Int): Float = restAngles[corner]

    /** Разбор нового тела: наносекунды углов покоя последнего [append] (стенд событий). */
    internal var dbgAnglesNs = 0L

    private fun angle(v: Int, p: Int, q: Int): Float {
        val ax = (body.x[p] - body.x[v]).toFloat(); val ay = (body.y[p] - body.y[v]).toFloat()
        val bx = (body.x[q] - body.x[v]).toFloat(); val by = (body.y[q] - body.y[v]).toFloat()
        val na = kotlin.math.sqrt(ax * ax + ay * ay); val nb = kotlin.math.sqrt(bx * bx + by * by)
        if (na < 1e-12f || nb < 1e-12f) return 0.0f
        // strictAcos, а не StrictMath.acos: те же биты, а на Android без нативного вызова (FdLibm.kt, 01.12.2026).
        return strictAcos(((ax * bx + ay * by) / (na * nb)).coerceIn(-1.0f, 1.0f).toDouble()).toFloat()
    }

    private companion object {
        fun key(a: Int, b: Int): Long = (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()

        /** Ребро к [b] в строке смежности [a] (start/other/edge — vertStart/vertOther/vertEdge); −1 — нет такого. */
        @Suppress("NOTHING_TO_INLINE")
        inline fun rowEdge(start: IntArray, other: IntArray, edge: IntArray, a: Int, b: Int): Int {
            for (s in start[a] until start[a + 1]) if (other[s] == b) return edge[s]
            return -1
        }

        /** Ребро пары ([a], [b]) среди первых [count] ключей (массив ключей — с запасом ёмкости), −1 — нет такого. */
        fun edgeIndex(edgeKeys: LongArray, count: Int, a: Int, b: Int): Int {
            if (a == b) return -1
            val i = java.util.Arrays.binarySearch(edgeKeys, 0, count, key(a, b))
            return if (i >= 0) i else -1
        }
    }
}

/**
 * Угол поверхности у вершины [v] — сумма углов покоя живых треугольников при ней ([BakedTopology.surfaceAngle]); массивы —
 * параметрами, чтобы проход по многим вершинам держал их в локальных (LocalSurface.updateRange, ArrayHeaders.kt).
 */
@Suppress("NOTHING_TO_INLINE")
internal inline fun surfaceAngleOf(v: Int, vertexTriStart: IntArray, vertexTriangles: IntArray, triAlive: BooleanArray,
                                   restAngles: FloatArray): Float {
    var angle = 0.0f
    for (s in vertexTriStart[v] until vertexTriStart[v + 1]) {
        val corner = vertexTriangles[s]
        if (triAlive[corner / 3]) angle += restAngles[corner]
    }
    return angle
}
