package io.github.some_example_name.physics.lab.bench

import io.github.some_example_name.physics.BodyDefinition
import io.github.some_example_name.physics.DBG_APPEND_PARTS
import io.github.some_example_name.physics.DBG_APPEND_SUBPARTS
import io.github.some_example_name.physics.DBG_BLOCK_BUILD_PARTS
import io.github.some_example_name.physics.DBG_BLOCK_TRANSFER_PARTS
import io.github.some_example_name.physics.DBG_COMPACT_SUBPARTS
import io.github.some_example_name.physics.PhysicsConfig
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.WorldScale
import io.github.some_example_name.physics.killEdgeNow
import io.github.some_example_name.physics.lab.io.SceneFile
import io.github.some_example_name.physics.lab.session.DemoSettings
import java.util.Locale

/**
 * ЦЕНА СОБЫТИЙ МИРА (задача «без пересборок мира», 28.11.2026; автор: «никаких пересборок мира, ни при каждом
 * рождении нового организма, смерти клетки, рождении клетки, разрыве связей, уплотнении»).
 *
 * По кругу, в постоянном порядке: гибель клетки, разрыв связи, рождение клетки (растущее тело), свободная частица
 * (добавить и убрать), удаление тела, уплотнение, дописывание того же тела. У события две цены: сам вызов и прибавка
 * к следующему шагу — на нём лениво пересобирается то, что держит ключом топологию или сон (OrgBuckets, PassChunks,
 * острова). Прибавка — шаг после события минус медиана шага без событий в начале круга.
 *
 * Последовательность постоянная, поэтому две сборки, которые ведут производное по-разному, обязаны дать один мир:
 * EVENT_HASH (позиции и скорости всех частиц после каждого круга) сверяет «до/после» побитово прямо на телефоне.
 *
 * Запуск: EventCostBench <сцена.scene> [кругов=20] [воркеров=1]. Мерить на телефоне (правило автора 27.11), пары
 * «до/после» — подряд, на остывшем телефоне.
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val bodies = SceneFile.loadBodies(args.getOrElse(0) { "docs/physics/scenes/showcase-30k.scene" })
    val rounds = args.getOrNull(1)?.toIntOrNull() ?: 20
    val workers = args.getOrNull(2)?.toIntOrNull() ?: 1
    require(bodies.size >= 3) { "нужно хотя бы три тела: растущее, удаляемое и прочие" }
    // Режим островов (01.12): ISLANDS=0/1/auto из окружения (или -Dislands=…). Без ключа — режим мира по умолчанию,
    // который выбирается по замеру времени; для сверки цены событий его закрепляют (см. stands-islands-fixed).
    val config = DemoSettings.fromEnvironment().snapshot().toMutableMap()
    (System.getenv("ISLANDS") ?: System.getProperty("islands"))?.let { config["ISLANDS"] = it }
    val world = PhysicsWorld(PhysicsConfig(config),
        workers = if (workers > 1) PhysicsWorkers.shared(workers) else null, scale = WorldScale.of(bodies[0]))
    val st = world.state
    st.quiet = true

    // Растущее тело — самое крупное: рождена его часть без второй половины обхода связей от клетки 0, и рождения
    // идут дальше в порядке обхода — у каждой следующей уже рождён сосед.
    val grow = (1 until bodies.size).maxBy { bodies[it].count }
    val order = bfsFromFirst(bodies[grow])
    var nextBirth = order.size / 2
    val born = BooleanArray(bodies[grow].count) { true }.also { b -> for (q in nextBirth until order.size) b[order[q]] = false }
    val ids = IntArray(bodies.size) { k -> if (k == grow) world.addBody(bodies[k], born) else world.addBody(bodies[k]) }

    // Свободные частицы — рядом над сценой, по одной на круг; убирается частица прошлого круга.
    var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    for (i in 0 until st.n) { if (st.px[i] < minX) minX = st.px[i]; if (st.px[i] > maxX) maxX = st.px[i]; if (st.py[i] > maxY) maxY = st.py[i] }
    val freeRadius = st.radius[0]
    var lastFree = -1
    // Где ставится новое тело (01.12). По умолчанию — по своему описанию, то есть ПОВЕРХ прежнего экземпляра того же тела
    // (он удаляется только после шага): шаг после нового тела тогда платит и за касания двух наложенных тел — в игре так
    // не бывает. EVENT_NEW_AT=side: копия ставится в зеркальную сцену справа, а следующая копия того же тела — обратно на
    // своё место; прежний экземпляр копию не задевает. Ход мира другой — отпечатки сверять только между прогонами с этим ключом.
    val sideways = (System.getenv("EVENT_NEW_AT") ?: System.getProperty("event.newAt")) == "side"
    // Уплотнение (01.12). По умолчанию стенд уплотняет мир явно на каждом круге — тогда новое тело всегда идёт сразу после
    // уплотнения, а оно заводит описание мира и часть массивов точно по длине, и запас ёмкости новому телу не достаётся.
    // EVENT_COMPACT=auto: мир уплотняется сам по доле удалённых (removeBody, 1/4), как в игре, где уплотнение редкое.
    val autoCompact = (System.getenv("EVENT_COMPACT") ?: System.getProperty("event.compact")) == "auto"
    val idleMs = (System.getenv("EVENT_IDLE_MS") ?: System.getProperty("event.idleMs"))?.toIntOrNull() ?: 0
    val idleNs = LongArray(rounds)
    // Занятость главного потока без события (EVENT_BUSY_MS, 01.12): шаг после того, как главный поток столько же крутился
    // вхолостую, пока воркеры спят. Контроль к шагу после нового тела: на S24 100k 4 мс занятости шаг не дорожали (и с
    // обходом 4 МБ постороннего массива — только первый подшаг, и с 600 КБ мусора — нет). Дорожание первых ~13 подшагов
    // давал отпечаток deepHash перед шагом: простой воркеров вызов + 8 мс (см. EVENT_DEEP_AFTER).
    val busyMs = (System.getenv("EVENT_BUSY_MS") ?: System.getProperty("event.busyMs"))?.toIntOrNull() ?: 0
    val busyNs = LongArray(rounds)
    var busySink = 0L
    // Сборки мусора за круг целиком (01.12): по завершению сборки счётчик ART растёт там, где она кончилась, — не всегда
    // в шаге, которому она мешала.
    val gcRound = LongArray(rounds)
    val deepAfter = (System.getenv("EVENT_DEEP_AFTER") ?: System.getProperty("event.deepAfter")) == "1"
    val deepNs = LongArray(rounds)
    // Второй шаг после нового тела (EVENT_AFTER2=1, 01.12), ещё до удаления прежнего экземпляра: прибавка, которая ушла ко
    // второму шагу, — разовая (холодный кэш, ленивое, пробуждение воркеров), а оставшаяся — от устройства мира с новым телом.
    // Лишний шаг меняет ход мира — отпечатки сверять только между прогонами с этим ключом.
    val after2 = (System.getenv("EVENT_AFTER2") ?: System.getProperty("event.after2")) == "1"
    val after2Ns = LongArray(rounds)
    // Подшаги шага после нового тела против шага без событий (EVENT_SUBSTEPS=1, 01.12): разовая прибавка ляжет в первый
    // подшаг (ленивое, холодный кэш), размазанная — во все. Крюк подшага выключает острова (TickScope) — мерить с ISLANDS=0.
    val substepsOn = (System.getenv("EVENT_SUBSTEPS") ?: System.getProperty("event.substeps")) == "1"
    val subEnd = LongArray(64)
    var subMax = 0
    // По кругам, а не суммой: круг с ростом ёмкости собирает мусор посреди шага после (на S24 100k — 65–72 мс), и среднее
    // по подшагам и стадиям показывало бы его одного. Печать — медианы по кругам.
    val quietSubR = Array(rounds) { LongArray(65) }; val afterSubR = Array(rounds) { LongArray(65) }
    val busySubR = Array(rounds) { LongArray(65) }
    if (substepsOn) st.dbgSubstepHook = { s -> subEnd[s] = System.nanoTime(); if (s + 1 > subMax) subMax = s + 1 }
    val sideShift = (maxX - minX) + 8 * freeRadius
    val atSide = BooleanArray(bodies.size)
    fun shifted(def: BodyDefinition, dx: Float): BodyDefinition = BodyDefinition(
        FloatArray(def.count) { def.x[it] + dx }, def.y, def.radius, def.isBone, def.isMuscle, def.linkA, def.linkB,
        def.triA, def.triB, def.triC, def.triRestArea2, def.boneClusters, def.muscleClusters, def.scale,
        def.linkRetireStart, def.linkRetireCells)

    val names = arrayOf("гибель клетки", "разрыв связи", "рождение клетки", "свободная +", "свободная −",
        "удаление тела", "уплотнение", "дописывание тела")
    val callNs = Array(names.size) { LongArray(rounds) }
    val afterNs = Array(names.size) { LongArray(rounds) }
    val quietNs = LongArray(rounds)
    // Сборки мусора на вызове нового тела, на шаге после него и на шаге без событий (01.12): на телефоне (ART) выделение
    // больших массивов будит сборщик, и платит за него не только сам вызов.
    val gcQuiet = GcTally(); val gcAppend = GcTally(); val gcAfterAppend = GcTally()
    // По кругам (01.12): сборки идут не в каждом вызове, а пачкой там, где мир упёрся в ёмкость, — медиана этого не видит.
    val gcAppendRound = LongArray(rounds)
    // Выделенные байты (только ПК, JMX): по частям вызова нового тела (BodyState.dbgAppendBytes) и всеми потоками на шаге
    // без событий и шаге после нового тела.
    // По кругам — медиана отделяет мусор каждого нового тела от редкого роста ёмкости в растущем мире.
    AllocProbe.install(st)
    val appendBytes = Array(DBG_APPEND_PARTS.size) { LongArray(rounds) }
    val bytesQuiet = LongArray(rounds); val bytesAfterAppend = LongArray(rounds)
    // Первая четверть кругов — прогрев JIT, в итог не идёт.
    val from = rounds / 4
    // Стадии шага (BodyState.dbgTimeNs): что именно дорожает на шаге после события — сумма по кругам после прогрева.
    st.dbgTimeOn = true
    val stages = st.dbgTimeNs.size
    val quietStage = LongArray(stages)
    val afterStage = Array(names.size) { LongArray(stages) }
    val after2Stage = LongArray(stages)
    // Стадии шага без событий и шага после нового тела по кругам — для медиан (см. quietSubR).
    val quietStageR = Array(rounds) { LongArray(stages) }; val afterAppendStageR = Array(rounds) { LongArray(stages) }
    // Разбор стадии «связи» по кругам (BodyState.dbgLinksNs и dbgLinksCount, 01.12): время, затем счёт.
    val linksSlots = st.dbgLinksNs.size + st.dbgLinksCount.size
    val quietLinksR = Array(rounds) { LongArray(linksSlots) }; val afterLinksR = Array(rounds) { LongArray(linksSlots) }
    // Широкая фаза касаний (BoundaryContacts.dbgBroadNs, 01.12) — тех же шагов; у сборок без счётчика — нули.
    val broadOn = try { st.contacts?.dbgBroadNs; true } catch (_: LinkageError) { false }
    fun broadNs(): Long = if (broadOn) st.contacts?.dbgBroadNs ?: 0L else 0L
    val quietBroadR = LongArray(rounds); val afterBroadR = LongArray(rounds)
    // Части самих вызовов уплотнения и дописывания (BodyState.dbgCompactNs, dbgAppendNs) — сумма по кругам после прогрева.
    // Разбора дописывания нет у сборок до 28.11: стенд гоняется и на них (сверка «до/после»), тогда части не печатаются.
    val partsOn = try { st.dbgAppendNs.size; DBG_APPEND_PARTS.size; true } catch (_: LinkageError) { false }
    val compactParts = LongArray(st.dbgCompactNs.size)
    val appendParts = LongArray(if (partsOn) st.dbgAppendNs.size else 0)
    // Части дописывания по кругам (01.12): медиана не видит редких кругов с ростом ёмкости, среднее — видит их одних.
    val appendPartsRound = Array(appendParts.size) { LongArray(rounds) }
    // Мельче внутри частей (BodyState.dbgAppendSubNs, 01.12) — только у сборок, где он есть.
    val subAppendOn = try { st.dbgAppendSubNs.size; DBG_APPEND_SUBPARTS.size; true } catch (_: LinkageError) { false }
    val appendSubRound = Array(if (subAppendOn) DBG_APPEND_SUBPARTS.size else 0) { LongArray(rounds) }
    // Мельче внутри уплотнения (dbgCompactSubNs, 29.11) — тоже только у новых сборок.
    val subOn = try { st.dbgCompactSubNs.size; DBG_COMPACT_SUBPARTS.size; true } catch (_: LinkageError) { false }
    val compactSub = LongArray(if (subOn) st.dbgCompactSubNs.size else 0)
    // Части полной сборки блоков при уплотнении (dbgBlockBuildNs, 29.11) — тоже только у новых сборок.
    val blockOn = try { st.dbgBlockBuildNs.size; DBG_BLOCK_BUILD_PARTS.size; true } catch (_: LinkageError) { false }
    val blockParts = LongArray(if (blockOn) st.dbgBlockBuildNs.size else 0)
    // Части переноса блоков при уплотнении (dbgBlockTransferNs, 30.11): у сборок с переносом полной сборки при уплотнении
    // нет, и её части (выше) остаются от прошлой сборки — печатаются, только если перенос не шёл.
    val transferOn = try { st.dbgBlockTransferNs.size; DBG_BLOCK_TRANSFER_PARTS.size; true } catch (_: LinkageError) { false }
    val transferParts = LongArray(if (transferOn) st.dbgBlockTransferNs.size else 0)
    var deep = CrowdScene.HASH_SEED
    var round = 0
    // Разбор расхождения двух сборок: -Devent.trace=1 печатает отпечаток мира после каждого шага (EVENT_TRACE круг шаг).
    val trace = System.getProperty("event.trace") != null
    var traceStep = 0
    fun stepInto(acc: LongArray, afterAppend: Boolean = false, sub: Array<LongArray>? = null, stageR: Array<LongArray>? = null): Long {
        val before = st.dbgTimeNs.copyOf()
        val linksNs0 = st.dbgLinksNs.copyOf(); val linksN0 = st.dbgLinksCount.copyOf()
        val broad0 = broadNs()
        val linksRow = if (stageR === quietStageR) quietLinksR[round] else if (stageR === afterAppendStageR) afterLinksR[round] else null
        val t0 = System.nanoTime()
        // Шаг после нового тела — своим методом: в профиле (JFR) его выборки отделяются от прочих шагов (01.12).
        val t = if (afterAppend) timeStepAfterAppend(world) else timeStep(world)
        val tEnd = System.nanoTime()
        if (round >= from) for (s in 0 until stages) acc[s] += st.dbgTimeNs[s] - before[s]
        if (stageR != null) for (s in 0 until stages) stageR[round][s] = st.dbgTimeNs[s] - before[s]
        if (linksRow != null) {
            for (k in linksNs0.indices) linksRow[k] = st.dbgLinksNs[k] - linksNs0[k]
            for (k in linksN0.indices) linksRow[linksNs0.size + k] = st.dbgLinksCount[k] - linksN0[k]
            (if (stageR === quietStageR) quietBroadR else afterBroadR)[round] = broadNs() - broad0
        }
        if (substepsOn && sub != null && subMax > 0) {
            val row = sub[round]
            for (i in 0 until subMax) row[i] = subEnd[i] - (if (i == 0) t0 else subEnd[i - 1])
            row[subMax] = tEnd - subEnd[subMax - 1]
        }
        if (trace) println("EVENT_TRACE %d %d %016x %016x".format(round, traceStep++,
            CrowdScene.hash(CrowdScene.HASH_SEED, st.n, st.px, st.py, st.vx, st.vy), deepHash(CrowdScene.HASH_SEED, st)))
        return t
    }
    var hash = CrowdScene.HASH_SEED
    // Шаг ДО всяких событий (EVENT_PRE=N шагов, 29.11): массивы у обеих сборок пока точного размера, поэтому разница
    // здесь — от кода шага, а не от запаса ёмкости после событий. Меняет ход мира, поэтому только по просьбе.
    val pre = (System.getenv("EVENT_PRE") ?: System.getProperty("event.pre"))?.toIntOrNull() ?: 0
    if (pre > 0) {
        val preNs = LongArray(pre); val preStage = LongArray(stages)
        repeat(pre / 2) { world.step() }
        for (k in 0 until pre) {
            val before = st.dbgTimeNs.copyOf()
            preNs[k] = timeStep(world)
            for (s in 0 until stages) preStage[s] += st.dbgTimeNs[s] - before[s]
        }
        println("EVENT_PRE шаг до событий: медиана %.2f мс (%d шагов)".format(preNs.sorted()[pre / 2] / 1e6, pre))
        println("EVENT_PRE_STAGES " + (0 until stages).joinToString("; ") { "%s %.2f".format(st.dbgTimeNames[it], preStage[it] / 1e6 / pre) })
    }
    repeat(5) { world.step() }
    for (r in 0 until rounds) {
        round = r
        val gcR0 = GcProbe.read()
        // Шаг без событий — второй подряд: первый ещё доделывает ленивое после события прошлого круга.
        world.step()
        val gq = GcProbe.read(); val bq = AllocProbe.allThreads()
        quietNs[r] = stepInto(quietStage, sub = quietSubR, stageR = quietStageR)
        if (r >= from) { gcQuiet.add(gq, GcProbe.read()); bytesQuiet[r] = AllocProbe.allThreads() - bq }
        // Простой главного потока без события (EVENT_IDLE_MS, 01.12): шаг после паузы той же длины, что вызов нового тела, —
        // сколько стоит само пробуждение воркеров (на телефоне они паркуются), а не физика события.
        if (idleMs > 0) { Thread.sleep(idleMs.toLong()); idleNs[r] = stepInto(LongArray(stages)) }
        if (busyMs > 0) {
            val until = System.nanoTime() + busyMs * 1_000_000L
            var x = busySink
            while (System.nanoTime() < until) { for (k in 0 until 1000) x = x * 6364136223846793005L + 1442695040888963407L }
            busySink = x
            busyNs[r] = stepInto(LongArray(stages), sub = busySubR)
        }

        val kd = pick(r, 0, grow, bodies.size)
        val first = world.bodyFirst(ids[kd]); val count = world.bodyCount(ids[kd])
        var cell = first + (r * 31) % count
        for (guard in 0 until count) { if (!st.cellDead[cell]) break; cell = first + (cell - first + 1) % count }
        callNs[0][r] = time { if (!st.cellDead[cell]) world.kill(cell) }; afterNs[0][r] = stepInto(afterStage[0])

        val ec = st.baked.edgeCount
        var e = ((r.toLong() * 104729L) % ec).toInt()
        for (guard in 0 until ec) { if (!st.baked.edgeDead[e]) break; e = (e + 1) % ec }
        callNs[1][r] = time { if (!st.baked.edgeDead[e]) st.killEdgeNow(e) }; afterNs[1][r] = stepInto(afterStage[1])

        if (nextBirth < order.size) {
            val c = world.bodyFirst(ids[grow]) + order[nextBirth++]
            callNs[2][r] = time { world.activate(c) }
        }
        afterNs[2][r] = stepInto(afterStage[2])

        val fx = minX + (maxX - minX) * ((r * 37) % 100) / 100f; val fy = maxY + 4 * freeRadius
        var id = -1
        callNs[3][r] = time { id = world.addFree(fx, fy, freeRadius) }; afterNs[3][r] = stepInto(afterStage[3])
        val drop = lastFree; lastFree = id
        callNs[4][r] = time { if (drop >= 0) world.removeFree(drop) }; afterNs[4][r] = stepInto(afterStage[4])

        // Новое тело — копия тела kr, пока в списках лежат записи погибших этого круга (упаковка по месту их ещё не
        // выбросила): так в игре — рождение организма посреди разрывов, а не сразу после уплотнения. Потом прежний
        // экземпляр удаляется, и мир уплотняется (если набралось).
        val kr = pick(r, 1, grow, bodies.size)
        var fresh = -1
        val def = if (!sideways) bodies[kr] else shifted(bodies[kr], if (atSide[kr]) 0f else sideShift)
        if (sideways) atSide[kr] = !atSide[kr]
        val g0 = GcProbe.read()
        callNs[7][r] = time { fresh = world.addBody(def) }
        val g1 = GcProbe.read()
        if (r >= from) gcAppend.add(g0, g1)
        gcAppendRound[r] = (g1 ushr 32) - (g0 ushr 32)
        if (r >= from && partsOn) for (k in appendParts.indices) { appendParts[k] += st.dbgAppendNs[k]; appendPartsRound[k][r] = st.dbgAppendNs[k] }
        for (k in appendSubRound.indices) appendSubRound[k][r] = st.dbgAppendSubNs[k]
        if (r >= from) for (k in appendBytes.indices) appendBytes[k][r] = st.dbgAppendBytes[k]
        // Скрытое состояние сразу после дописывания: новое тело наследует хвост списков (выдержку пластики и др.).
        // Проход по всем спискам мира в главном потоке, пока воркеры спят: на S24 100k он удлинял простой перед шагом
        // после, и шаг после дорожал от остывших ядер (01.12). EVENT_DEEP_AFTER=1 — тот же отпечаток после шага после
        // (EVENT_DEEP тогда другой — сверять только между прогонами с этим ключом).
        if (!deepAfter) { val t = System.nanoTime(); deep = deepHash(deep, st); deepNs[r] = System.nanoTime() - t }
        if (trace) {
            val sections = io.github.some_example_name.physics.RustDigest.sections(io.github.some_example_name.physics.RustDigest.of(st))
            println("EVENT_SECTIONS $r " + sections.entries.joinToString(" ") { (k, v) -> "$k=%08x".format(v.contentHashCode()) })
            var stale = 0; var first = -1
            for (c in 0 until st.conCount) {
                val e = st.conEdge[c]
                val want = !st.baked.edgeDead[e] && st.baked.triUse[e] <= 1
                if (st.conBoundary[c] != want) { stale++; if (first < 0) first = c }
            }
            println("EVENT_BOUNDARY $r stale=$stale first=$first conCount=${st.conCount}")
            // Структура топологии по живым длинам (в отпечатке RustDigest её нет — она выводится из описания).
            val b = st.baked; val nn = st.n; val m = b.edgeCount; val tc = st.body.triCount
            fun hi(a: IntArray, len: Int) = a.copyOf(len).contentHashCode()
            println("EVENT_TOPO $r vertStart=%08x vertOther=%08x vertEdge=%08x vertexTriStart=%08x vertexTriangles=%08x triEdge=%08x linkEdge=%08x m=$m".format(
                hi(b.vertStart, nn + 1), hi(b.vertOther, b.vertStart[nn]), hi(b.vertEdge, b.vertStart[nn]),
                hi(b.vertexTriStart, nn + 1), hi(b.vertexTriangles, b.vertexTriStart[nn]),
                hi(b.triEdge, 3 * tc), hi(b.linkEdge, st.body.linkCount)))
            System.getProperty("event.dump")?.let { dir ->
                for ((k, v) in sections) java.io.File(dir, "r$r-$k.bin").writeBytes(v)
                java.io.File(dir, "r$r-counts.txt").writeText("n=${st.n} conCount=${st.conCount} triCount=${st.triCount} edges=${st.baked.edgeCount}\n")
            }
        }
        val g2 = GcProbe.read(); val b2 = AllocProbe.allThreads()
        afterNs[7][r] = stepInto(afterStage[7], afterAppend = true, sub = afterSubR, stageR = afterAppendStageR)
        if (r >= from) { gcAfterAppend.add(g2, GcProbe.read()); bytesAfterAppend[r] = AllocProbe.allThreads() - b2 }
        if (deepAfter) { val t = System.nanoTime(); deep = deepHash(deep, st); deepNs[r] = System.nanoTime() - t }
        if (after2) after2Ns[r] = stepInto(after2Stage)
        callNs[5][r] = time { world.removeBody(ids[kr]) }; afterNs[5][r] = stepInto(afterStage[5])
        ids[kr] = fresh
        callNs[6][r] = time { if (!autoCompact && world.removedParticles > 0) world.compact() }
        // Части уплотнения есть и у сборок до 28.11 (dbgCompactNs) — их печатают обе стороны пары.
        if (r >= from) for (k in compactParts.indices) compactParts[k] += st.dbgCompactNs[k]
        if (r >= from && subOn) for (k in compactSub.indices) compactSub[k] += st.dbgCompactSubNs[k]
        if (r >= from && blockOn) for (k in blockParts.indices) blockParts[k] += st.dbgBlockBuildNs[k]
        if (r >= from && transferOn) for (k in transferParts.indices) transferParts[k] += st.dbgBlockTransferNs[k]
        afterNs[6][r] = stepInto(afterStage[6])

        hash = CrowdScene.hash(hash, st.n, st.px, st.py, st.vx, st.vy)
        deep = deepHash(deep, st)
        gcRound[r] = (GcProbe.read() ushr 32) - (gcR0 ushr 32)
    }
    st.dbgTimeOn = false
    println("EVENT_DEEP_MS отпечаток скрытого состояния %s шага после: медиана %.2f мс".format(
        if (deepAfter) "после" else "ДО", deepNs.copyOfRange(rounds / 4, rounds).sorted()[(rounds - rounds / 4) / 2] / 1e6))
    println("EVENT_GC_ROUNDS сборок за круг: " + (from until rounds).joinToString(" ") { "$it:${gcRound[it]}" })

    fun med(a: LongArray) = a.copyOfRange(from, a.size).sorted().let { it[it.size / 2] } / 1e6
    fun worst(a: LongArray) = a.copyOfRange(from, a.size).max() / 1e6
    fun mean(a: LongArray) = a.copyOfRange(from, a.size).average() / 1e6
    val measured = rounds - from
    val quiet = med(quietNs)
    println("EVENT мир: частиц=${st.n} тел=${bodies.size} воркеров=$workers кругов=$rounds шаг без событий: медиана %.2f мс".format(quiet) +
        " (спящих организмов %d из %d)".format(st.sleep.asleepCount, st.organismCount))
    if (idleMs > 0) println("EVENT простой %d мс   шаг после: медиана %.2f, прибавка %.2f мс".format(idleMs, med(idleNs), med(idleNs) - quiet))
    if (busyMs > 0) println("EVENT занятость %d мс шаг после: медиана %.2f, прибавка %.2f мс (%d)".format(busyMs, med(busyNs), med(busyNs) - quiet, busySink and 1L))
    fun medCol(rows: Array<LongArray>, i: Int) = (from until rounds).map { rows[it][i] }.sorted().let { it[it.size / 2] } / 1e6
    if (substepsOn && subMax > 0) println("EVENT_SUBSTEPS шаг после нового тела − шаг без событий, мс (медианы по кругам): " +
        (0..subMax).joinToString(" ") { i -> "%s %+.2f".format(if (i < subMax) "п$i" else "конец", medCol(afterSubR, i) - medCol(quietSubR, i)) })
    if (substepsOn && subMax > 0 && busyMs > 0) println("EVENT_SUBSTEPS занятость − шаг без событий, мс (медианы по кругам): " +
        (0..subMax).joinToString(" ") { i -> "%s %+.2f".format(if (i < subMax) "п$i" else "конец", medCol(busySubR, i) - medCol(quietSubR, i)) })
    run {
        val names = listOf("блоки воркерами", "доработка блоков", "швы воркерами", "доработка швов", "в одном потоке")
        val counts = listOf("доработано блоков", "блоков без параллели", "доработано швов", "подшагов в одном потоке")
        fun row(rows: Array<LongArray>) = names.indices.joinToString("; ") { "%s %.2f".format(names[it], medCol(rows, it)) } + " мс; " +
            counts.indices.joinToString("; ") { k -> "%s %d".format(counts[k], (from until rounds).map { rows[it][names.size + k] }.sorted()[(rounds - from) / 2]) }
        println("EVENT_LINKS шаг без событий (медианы): " + row(quietLinksR))
        println("EVENT_LINKS шаг после нового тела (медианы): " + row(afterLinksR))
        println("EVENT_BROAD широкая фаза касаний за шаг (медианы): шаг без событий %.2f, шаг после нового тела %.2f мс".format(
            med(quietBroadR), med(afterBroadR)))
    }
    println("EVENT_STAGES_MED дописывание тела (медианы по кругам) " + (0 until stages)
        .map { it to medCol(afterAppendStageR, it) - medCol(quietStageR, it) }.sortedByDescending { it.second }.take(6)
        .filter { it.second >= 0.05 }.joinToString("; ") { (s, d) -> "%s %+.2f".format(st.dbgTimeNames[s], d) })
    if (after2) {
        println("EVENT второй шаг после нового тела: медиана %.2f, прибавка %.2f мс".format(med(after2Ns), med(after2Ns) - quiet))
        val diff = DoubleArray(stages) { s -> (after2Stage[s] - quietStage[s]) / 1e6 / measured }
        val top = (0 until stages).sortedByDescending { diff[it] }.take(4).filter { diff[it] >= 0.05 }
        println("EVENT_STAGES второй шаг после    %s; вне таймеров %+.2f мс".format(
            top.joinToString("; ") { "%s %+.2f".format(st.dbgTimeNames[it], diff[it]) }, (mean(after2Ns) - mean(quietNs)) - diff.sum()))
    }
    for (k in names.indices) {
        println("EVENT %-18s вызов: медиана %.3f худшее %.3f мс | шаг после: медиана %.2f, прибавка %.2f мс".format(
            names[k], med(callNs[k]), worst(callNs[k]), med(afterNs[k]), med(afterNs[k]) - quiet))
        // Куда ушла прибавка: стадии, подорожавшие сильнее всего (среднее за круг), и то, что вне таймеров стадий.
        val diff = DoubleArray(stages) { s -> (afterStage[k][s] - quietStage[s]) / 1e6 / measured }
        val top = (0 until stages).sortedByDescending { diff[it] }.take(4).filter { diff[it] >= 0.05 }
        val outside = (mean(afterNs[k]) - mean(quietNs)) - diff.sum()
        println("EVENT_STAGES %-18s %s; вне таймеров %+.2f мс".format(names[k],
            top.joinToString("; ") { "%s %+.2f".format(st.dbgTimeNames[it], diff[it]) }, outside))
    }
    // Шаг без событий по стадиям (среднее за круг, мс): сверка двух сборок, где именно разница в обычном шаге (29.11).
    println("EVENT_QUIET_STAGES " + (0 until stages).joinToString("; ") { "%s %.2f".format(st.dbgTimeNames[it], quietStage[it] / 1e6 / measured) })
    // Куда уходит сам вызов (среднее за круг): уплотнение — части WorldCompaction, дописывание — DBG_APPEND_PARTS.
    val compactNames = arrayOf("разрывы", "карты и описание", "массивы и списки", "топология", "контур и поверхность",
        "сон и пределы", "контакты", "решатель")
    println("EVENT_PARTS уплотнение " + compactNames.indices.joinToString("; ") { "%s %.2f".format(compactNames[it], compactParts[it] / 1e6 / measured) })
    if (partsOn) println("EVENT_PARTS дописывание " + DBG_APPEND_PARTS.indices.joinToString("; ") { "%s %.2f".format(DBG_APPEND_PARTS[it], appendParts[it] / 1e6 / measured) })
    if (partsOn) println("EVENT_PARTS_MED дописывание " + DBG_APPEND_PARTS.indices.joinToString("; ") { "%s %.2f".format(DBG_APPEND_PARTS[it], med(appendPartsRound[it])) })
    if (subAppendOn) println("EVENT_SUBPARTS_MED дописывание " + DBG_APPEND_SUBPARTS.indices.joinToString("; ") { "%s %.3f".format(DBG_APPEND_SUBPARTS[it], med(appendSubRound[it])) })
    // Только круги с крупными телами (не меньше 0.8 наибольшего среди измеренных): цена на клетку без примеси мелких тел.
    run {
        val sizeOf = IntArray(rounds) { bodies[pick(it, 1, grow, bodies.size)].count }
        val big = (from until rounds).maxOf { sizeOf[it] }
        val bigRounds = (from until rounds).filter { sizeOf[it] * 5 >= big * 4 }
        fun medOf(a: LongArray) = bigRounds.map { a[it] }.sorted()[bigRounds.size / 2] / 1e6
        println("EVENT_BIG крупные тела (клеток ≥ %d, кругов %d): вызов %.3f мс".format(big * 4 / 5, bigRounds.size, medOf(callNs[7])) +
            (if (subAppendOn) "; " + DBG_APPEND_SUBPARTS.indices.joinToString("; ") { "%s %.3f".format(DBG_APPEND_SUBPARTS[it], medOf(appendSubRound[it])) } else ""))
    }
    if (subOn) println("EVENT_SUBPARTS уплотнение " + DBG_COMPACT_SUBPARTS.indices.joinToString("; ") { "%s %.2f".format(DBG_COMPACT_SUBPARTS[it], compactSub[it] / 1e6 / measured) })
    val transferred = transferOn && transferParts.any { it > 0L }
    if (blockOn && !transferred) println("EVENT_BLOCKPARTS уплотнение " + DBG_BLOCK_BUILD_PARTS.indices.joinToString("; ") { "%s %.2f".format(DBG_BLOCK_BUILD_PARTS[it], blockParts[it] / 1e6 / measured) })
    if (transferred) println("EVENT_TRANSFERPARTS уплотнение " + DBG_BLOCK_TRANSFER_PARTS.indices.joinToString("; ") { "%s %.2f".format(DBG_BLOCK_TRANSFER_PARTS[it], transferParts[it] / 1e6 / measured) })
    // Память и сборщик мусора за весь прогон (29.11): запас ёмкости держит кучу полнее — сборщик чаще? На телефоне —
    // счётчики ART (android.os.Debug), на ПК их нет. Живой объём — после System.gc(), когда замеры уже сняты.
    val gcStats = try {
        val m = Class.forName("android.os.Debug").getMethod("getRuntimeStat", String::class.java)
        listOf("art.gc.gc-count", "art.gc.gc-time", "art.gc.blocking-gc-count", "art.gc.blocking-gc-time")
            .joinToString(" ") { k -> "${k.removePrefix("art.gc.")}=${m.invoke(null, k)}" }
    } catch (_: Throwable) { "" }
    println("EVENT_GC за %d кругов: шаг без событий %s; новое тело: вызов %s, шаг после %s".format(
        rounds - rounds / 4, gcQuiet, gcAppend, gcAfterAppend))
    val callTotal = LongArray(rounds) { r -> appendBytes.sumOf { it[r] } }
    // Новое тело по кругам: время вызова, сборки мусора в нём (и КБ на ПК), частиц мира после круга не печатаем — он растёт
    // на тело за круг (удалённые лежат до уплотнения).
    // С первого круга, с размером тела (01.12): тело круга r — номер pick(r, 1, …), то есть тела идут по кругу одно за другим,
    // а размеры у них разные (showcase-30k: от десятков до тысяч клеток) — медиана вызова зависит от того, какие тела попали
    // в прогон (ПК 30k: 40 кругов 2.0 мс, 200 кругов 0.49); сравнивать «до/после» — при одном числе кругов. Первые круги
    // ещё и холоднее (JIT): у тех же тел через 90 кругов вызов в 2–3 раза быстрее, дальше — так же.
    println("EVENT_APPEND_COLD вызов по кругам с первого, мс/клеток: " + (0 until rounds).joinToString(" ") {
        "%.1f/%d".format(callNs[7][it] / 1e6, bodies[pick(it, 1, grow, bodies.size)].count)
    })
    println("EVENT_APPEND_ROUNDS круг:мс/сборок${if (AllocProbe.on) "/КБ" else ""} " + (from until rounds).joinToString(" ") { r ->
        "%d:%.1f/%d".format(r, callNs[7][r] / 1e6, gcAppendRound[r]) + (if (AllocProbe.on) "/%d".format(callTotal[r] / 1024) else "")
    })
    if (AllocProbe.on) {
        fun kb(a: LongArray) = med(a) * 1e6 / 1024.0
        fun meanKb(a: LongArray) = mean(a) * 1e6 / 1024.0
        println("EVENT_ALLOC КБ, медиана (среднее): шаг без событий %.0f (%.0f); новое тело: вызов %.0f (%.0f), шаг после %.0f (%.0f)".format(
            kb(bytesQuiet), meanKb(bytesQuiet), kb(callTotal), meanKb(callTotal), kb(bytesAfterAppend), meanKb(bytesAfterAppend)))
        println("EVENT_ALLOC_PARTS дописывание, КБ медиана " + DBG_APPEND_PARTS.indices.joinToString("; ") { "%s %.0f".format(DBG_APPEND_PARTS[it], kb(appendBytes[it])) })
        println("EVENT_ALLOC_PARTS дописывание, КБ среднее / наибольшее " + DBG_APPEND_PARTS.indices.joinToString("; ") {
            "%s %.0f / %.0f".format(DBG_APPEND_PARTS[it], meanKb(appendBytes[it]), appendBytes[it].copyOfRange(from, rounds).max() / 1024.0)
        })
    }
    System.gc()
    val rt = Runtime.getRuntime()
    println("EVENT_MEM живое %.1f МБ куча %.1f МБ %s".format((rt.totalMemory() - rt.freeMemory()) / 1048576.0, rt.totalMemory() / 1048576.0, gcStats))
    println("EVENT_HASH %016x".format(hash))
    println("EVENT_DEEP %016x".format(deep))
}

/**
 * Отпечаток живых записей рабочих списков вместе с тем, что положение частиц выдаёт не сразу: выдержка пластики,
 * возраст и цель дорастания, пометка инверсии. Записи погибших рёбер и треугольников пропускаются: упаковка по месту
 * держит их в списках дольше прежней, а живые идут в том же порядке. Поля — те, что есть и у сборок до 28.11.
 */
private fun deepHash(h0: Long, st: io.github.some_example_name.physics.BodyState): Long {
    var h = h0
    fun mix(v: Long) { h = (h xor v) * -7046029254386353131L }
    val dead = st.baked.edgeDead; val unborn = st.baked.edgeUnborn
    for (c in 0 until st.conCount) {
        val e = st.conEdge[c]
        if (dead[e] && !(e < unborn.size && unborn[e])) continue
        mix(st.conA[c].toLong()); mix(st.conB[c].toLong()); mix(st.conRest[c].toRawBits().toLong())
        mix(if (c < st.conHold.size) st.conHold[c].toLong() else -1L)
        mix(if (c < st.conGrowAge.size) st.conGrowAge[c].toLong() else -1L)
        mix(if (c < st.conGrowTarget.size) st.conGrowTarget[c].toRawBits().toLong() else -1L)
    }
    val alive = st.baked.triAlive; val triUnborn = st.baked.triUnborn
    for (t in 0 until st.triCount) {
        val id = st.triId[t]
        if (!alive[id] && !(id < triUnborn.size && triUnborn[id])) continue
        mix(id.toLong()); mix(st.triRestArea2[t].toRawBits().toLong())
        mix(if (t < st.triHold.size) st.triHold[t].toLong() else -1L)
        mix(if (t < st.triInverted.size && st.triInverted[t]) 1L else 0L)
    }
    return h
}

/** Тело в кругу [r]: номера 1…size−1 кроме растущего [skip]; [salt] разводит выбор для разных событий. */
private fun pick(r: Int, salt: Int, skip: Int, size: Int): Int {
    var k = 1 + (r * 7919 + salt * 4099) % (size - 1)
    if (k == skip) k = 1 + k % (size - 1)
    return k
}

private inline fun time(block: () -> Unit): Long {
    val t = System.nanoTime(); block(); return System.nanoTime() - t
}

private fun timeStep(world: PhysicsWorld): Long = time { world.step() }

private fun timeStepAfterAppend(world: PhysicsWorld): Long = time { world.step() }

/** Число и время сборок мусора: на телефоне — счётчики ART (android.os.Debug), на ПК — JMX; иначе нули. */
private object GcProbe {
    private val art: java.lang.reflect.Method? = try {
        Class.forName("android.os.Debug").getMethod("getRuntimeStat", String::class.java)
    } catch (_: Throwable) { null }

    /** (число сборок shl 32) or (время, мс). */
    fun read(): Long = try {
        val m = art
        if (m != null) pack((m.invoke(null, "art.gc.gc-count") as String).toLong(), (m.invoke(null, "art.gc.gc-time") as String).toLong())
        else jmx()
    } catch (_: Throwable) { 0L }

    private fun jmx(): Long {
        var c = 0L; var t = 0L
        for (b in java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) { c += maxOf(0L, b.collectionCount); t += maxOf(0L, b.collectionTime) }
        return pack(c, t)
    }

    private fun pack(count: Long, ms: Long) = (count shl 32) or (ms and 0xffffffffL)
}

/** Выделенные байты потоков (только HotSpot: com.sun.management.ThreadMXBean); на телефоне — выключено. */
private object AllocProbe {
    private var mx: com.sun.management.ThreadMXBean? = null
    val on: Boolean get() = mx != null

    fun install(st: io.github.some_example_name.physics.BodyState) {
        try {
            val b = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
            if (!b.isThreadAllocatedMemorySupported) return
            b.isThreadAllocatedMemoryEnabled = true
            mx = b
            st.dbgAllocProbe = io.github.some_example_name.physics.BodyState.AllocProbe { b.currentThreadAllocatedBytes }
        } catch (_: Throwable) { mx = null }
    }

    fun allThreads(): Long {
        val b = mx ?: return 0L
        var s = 0L
        for (v in b.getThreadAllocatedBytes(b.allThreadIds)) if (v > 0) s += v
        return s
    }
}

private class GcTally {
    private var count = 0L; private var ms = 0L
    fun add(before: Long, after: Long) { count += (after ushr 32) - (before ushr 32); ms += (after and 0xffffffffL) - (before and 0xffffffffL) }
    override fun toString() = "сборок $count ($ms мс)"
}

/** Клетки куска тела с клеткой 0 в порядке обхода связей в ширину; клетки других кусков сюда не входят. */
private fun bfsFromFirst(def: BodyDefinition): IntArray {
    val n = def.count
    val start = IntArray(n + 1)
    for (l in 0 until def.linkCount) { start[def.linkA[l] + 1]++; start[def.linkB[l] + 1]++ }
    for (i in 0 until n) start[i + 1] += start[i]
    val adj = IntArray(start[n]); val fill = start.copyOf()
    for (l in 0 until def.linkCount) { val a = def.linkA[l]; val b = def.linkB[l]; adj[fill[a]++] = b; adj[fill[b]++] = a }
    val seen = BooleanArray(n); val order = IntArray(n)
    var head = 0; var tail = 0
    seen[0] = true; order[tail++] = 0
    while (head < tail) {
        val v = order[head++]
        for (q in start[v] until start[v + 1]) { val u = adj[q]; if (!seen[u]) { seen[u] = true; order[tail++] = u } }
    }
    return order.copyOf(tail)
}
