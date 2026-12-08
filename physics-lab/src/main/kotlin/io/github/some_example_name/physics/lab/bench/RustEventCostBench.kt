package io.github.some_example_name.physics.lab.bench

import io.github.some_example_name.physics.BodyDefinition
import io.github.some_example_name.physics.PhysicsConfig
import io.github.some_example_name.physics.PhysicsWorkers
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.RustEngine
import io.github.some_example_name.physics.WorldScale
import io.github.some_example_name.physics.lab.io.SceneFile
import io.github.some_example_name.physics.lab.session.DemoSettings
import java.util.Locale

/**
 * ЦЕНА СОБЫТИЙ МИРА НА ОБОИХ ДВИЖКАХ (задача «без пересборок мира», 28.11.2026). Та же последовательность, что у
 * EventCostBench основной сессии (ветка float-physics): по кругу гибель клетки, разрыв связи, рождение клетки, свободная
 * частица (добавить и убрать), удаление тела, уплотнение, дописывание того же тела; у события — цена вызова и прибавка
 * к следующему шагу (шаг после события минус медиана шага без событий в начале круга). Отличие — всё через фасад
 * PhysicsWorld (разрыв — `killEdge`, выбор ребра — `edgeCount`/`isEdgeDead`), поэтому с движком Rust события и шаги
 * идут в Rust, а вызов включает и копию зеркала игры. Стадий шага нет (таймеры стадий — только у Kotlin).
 *
 * EVENT_HASH — позиции и скорости всех частиц после каждого круга: у Kotlin и Rust обязан совпасть (биты одни), и с
 * EventCostBench на той же сцене — тоже (последовательность та же).
 *
 * Запуск: RustEventCostBench <сцена.scene> [кругов=20] [воркеров=1] [kotlin|rust]. Один движок в процессе: в режиме
 * rust пул воркеров Kotlin останавливается сразу после создания мира (два пула в процессе мешают друг другу — S24).
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val bodies = SceneFile.loadBodies(args.getOrElse(0) { "docs/physics/scenes/showcase-30k.scene" })
    val rounds = args.getOrNull(1)?.toIntOrNull() ?: 20
    val workers = args.getOrNull(2)?.toIntOrNull() ?: 1
    val engine = args.getOrNull(3) ?: "kotlin"
    require(engine == "kotlin" || engine == "rust") { "движок: kotlin или rust, а не $engine" }
    // Порядок круга: old — удаление, уплотнение, потом новое тело (как было до 29.11, числа docs/RUST_PORT.md 28.11);
    // mid — новое тело посреди разрывов круга, до удаления и уплотнения (как EventCostBench основной сессии с 29.11:
    // так в игре — рождение организма, пока в списках лежат записи погибших; уплотнение перед ним — редкость).
    val midAppend = when (val o = args.getOrNull(4) ?: "old") { "old" -> false; "mid" -> true; else -> error("порядок: old или mid, а не $o") }
    require(bodies.size >= 3) { "нужно хотя бы три тела: растущее, удаляемое и прочие" }
    RustEngine.preferRust = engine == "rust"
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    // Режим островов (как у EventCostBench, 01.12.2026): ISLANDS=0/1/auto из окружения (или -Dislands=…). Без ключа —
    // режим мира по умолчанию, который выбирается по замеру времени.
    val config = DemoSettings.fromEnvironment().snapshot().toMutableMap()
    (System.getenv("ISLANDS") ?: System.getProperty("islands"))?.let { config["ISLANDS"] = it }
    val world = PhysicsWorld(PhysicsConfig(config), workers = pool, scale = WorldScale.of(bodies[0]))
    check(world.isRustEngine == (engine == "rust")) { "мир не на движке $engine (${io.github.some_example_name.physics.rust.RustPhysics.loadError})" }
    if (engine == "rust") pool?.shutdown()
    val st = world.state
    st.quiet = true

    // Растущее тело — самое крупное: рождена его часть без второй половины обхода связей от клетки 0.
    val grow = (1 until bodies.size).maxBy { bodies[it].count }
    val order = bfsFromFirst(bodies[grow])
    var nextBirth = order.size / 2
    val born = BooleanArray(bodies[grow].count) { true }.also { b -> for (q in nextBirth until order.size) b[order[q]] = false }
    val ids = IntArray(bodies.size) { k -> if (k == grow) world.addBody(bodies[k], born) else world.addBody(bodies[k]) }

    var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    for (i in 0 until st.n) { if (st.px[i] < minX) minX = st.px[i]; if (st.px[i] > maxX) maxX = st.px[i]; if (st.py[i] > maxY) maxY = st.py[i] }
    val freeRadius = st.radius[0]
    var lastFree = -1
    // ГДЕ СТАВИТЬ КОПИЮ ТЕЛА (EVENT_NEW_AT, как у EventCostBench основной сессии, 01.12.2026): home — по описанию, то
    // есть прямо поверх прежнего экземпляра (в порядке mid тот удаляется только после шага — два наложенных тела дают в
    // этом шаге глубокие касания, гибель и разрывы: прибавка к шагу — артефакт стенда); side — в зеркальную сцену справа
    // (сдвиг — ширина сцены плюс 8 радиусов), следующая копия того же тела — обратно на своё место.
    val newAt = (args.getOrNull(5) ?: System.getenv("EVENT_NEW_AT") ?: "home").lowercase()
    require(newAt == "home" || newAt == "side") { "EVENT_NEW_AT: home или side, а не $newAt" }
    val sideDx = (maxX - minX) + 8f * freeRadius
    val away = BooleanArray(bodies.size)
    fun copyOf(k: Int): BodyDefinition {
        if (newAt == "home") return bodies[k]
        val b = bodies[k]
        val wasAway = away[k]
        away[k] = !wasAway
        if (wasAway) return b
        return BodyDefinition(FloatArray(b.count) { b.x[it] + sideDx }, b.y, b.radius, b.isBone, b.isMuscle, b.linkA, b.linkB,
            b.triA, b.triB, b.triC, b.triRestArea2, b.boneClusters, b.muscleClusters, b.scale, b.linkRetireStart, b.linkRetireCells)
    }

    val names = arrayOf("гибель клетки", "разрыв связи", "рождение клетки", "свободная +", "свободная −",
        "удаление тела", "уплотнение", "дописывание тела")
    val callNs = Array(names.size) { LongArray(rounds) }
    val afterNs = Array(names.size) { LongArray(rounds) }
    val quietNs = LongArray(rounds)
    val from = rounds / 4
    // Куда уходит вызов дописывания (части DBG_APPEND_PARTS, у Rust — те же места): сумма по кругам после прогрева.
    val appendParts = LongArray(io.github.some_example_name.physics.DBG_APPEND_PARTS.size)
    // Куда уходит вызов уплотнения (29.11): те же места, что у EventCostBench, — 8 частей, подчасти и полная сборка
    // блоков, у Rust те же места (операции 157–159); сумма по уплотнениям после прогрева.
    val compactParts = LongArray(8)
    val compactSub = LongArray(io.github.some_example_name.physics.DBG_COMPACT_SUBPARTS.size)
    val blockParts = LongArray(io.github.some_example_name.physics.DBG_BLOCK_BUILD_PARTS.size)
    // Части переноса блоков (30.11, шаг 3 «без пересборок мира»; у Rust — операция 161): при переносе полной сборки при
    // уплотнении нет, и её части остаются от прошлой — печатаются, только если переноса не было (как у EventCostBench).
    val transferParts = LongArray(io.github.some_example_name.physics.DBG_BLOCK_TRANSFER_PARTS.size)
    var compactMeasured = 0
    // Уплотнение (как у EventCostBench, 01.12.2026): по умолчанию стенд уплотняет мир явно на каждом круге, и новое тело
    // в порядке old всегда идёт сразу после уплотнения. EVENT_COMPACT=auto: мир уплотняется сам по доле удалённых
    // (removeBody, 1/4), как в игре, где уплотнение редкое.
    val autoCompact = (System.getenv("EVENT_COMPACT") ?: System.getProperty("event.compact")) == "auto"
    fun compactTimed(r: Int): Long {
        var done = false
        val ns = timeOf { if (!autoCompact && world.removedParticles > 0) { world.compact(); done = true } }
        if (done && r >= from) {
            compactMeasured++
            for (k in compactParts.indices) compactParts[k] += world.compactPartNs(k)
            for (k in compactSub.indices) compactSub[k] += world.compactSubPartNs(k)
            for (k in blockParts.indices) blockParts[k] += world.blockBuildPartNs(k)
            for (k in transferParts.indices) transferParts[k] += world.blockTransferPartNs(k)
        }
        return ns
    }
    // Стадии шага у Rust (01.12.2026, задача «ускорить новое тело»: что в шаге после события идёт по всему миру) — суммы
    // по кругам после прогрева для шага без событий и шагов после разрыва, нового тела и уплотнения; плюс время раскраски
    // наборов за шаг (операция 162). У Kotlin стадий здесь нет (свои таймеры — в EventCostBench).
    val stepNames = arrayOf("мышцы и множители", "начало тика", "острова", "блоки", "касания", "прочее подшагов",
        "после подшагов", "рамка")
    val stepOn = world.stepPartNs(0) >= 0
    // «после простоя» — шаг после паузы главного потока без события (EVENT_IDLE_MS, ниже): контроль к шагу после нового тела.
    val stepCats = arrayOf("тишина", "после разрыва", "после дописывания", "после уплотнения", "после простоя")
    val stepSums = Array(stepCats.size) { LongArray(stepNames.size + 1) }
    // Части касаний подшагов (операция 162, стадии 9–15; 01.12.2026: что в касаниях шага после нового тела дороже тишины).
    val ctNames = arrayOf("prepare", "из него широкая фаза", "сон", "импульс касаний", "кости", "решение",
        "гибель, пробой и контур")
    val ctSums = Array(stepCats.size) { LongArray(ctNames.size) }
    // Время по подшагам (операция 167; 01.12.2026, совет основной сессии): работа по новому телу сидит в первом подшаге, а
    // простой воркеров перед шагом тянется по нескольким. Печать — первые SUB_SHOWN подшагов и сумма остальных.
    // По кругам, чтобы печатать медиану: в круге с ростом ёмкости средние раздуваются (совет основной сессии).
    val subRounds = Array(stepCats.size) { Array(rounds) { LongArray(32) } }
    var subCount = 0
    fun stepTimed(r: Int, cat: Int): Long {
        val c0 = if (stepOn) world.stepPartNs(8) else 0L
        val ns = timeOf { world.step() }
        if (stepOn && r >= from) {
            val s = stepSums[cat]
            for (k in stepNames.indices) s[k] += world.stepPartNs(k)
            s[stepNames.size] += world.stepPartNs(8) - c0
            for (k in ctNames.indices) ctSums[cat][k] += world.stepPartNs(9 + k)
            for (k in 0 until 32) {
                val t = world.substepNs(k)
                subRounds[cat][r][k] = t
                if (t > 0 && k + 1 > subCount) subCount = k + 1
            }
        }
        return ns
    }
    // ПРОСТОЙ БЕЗ СОБЫТИЯ (EVENT_IDLE_MS, как у EventCostBench основной сессии; 01.12.2026): после шага без событий главный
    // поток спит столько же, сколько длится вызов нового тела, и шаг после такого простоя меряется отдельно — сколько в
    // «шаге после нового тела» стоит само пробуждение воркеров (на телефоне они паркуются), а не физика события.
    val idleMs = (System.getenv("EVENT_IDLE_MS") ?: System.getProperty("event.idleMs"))?.toIntOrNull() ?: 0
    val idleNs = LongArray(rounds)
    var hash = CrowdScene.HASH_SEED
    repeat(5) { world.step() }
    for (r in 0 until rounds) {
        world.step()
        quietNs[r] = stepTimed(r, 0)
        if (idleMs > 0) { Thread.sleep(idleMs.toLong()); idleNs[r] = stepTimed(r, 4) }

        val kd = pickBody(r, 0, grow, bodies.size)
        val first = world.bodyFirst(ids[kd]); val count = world.bodyCount(ids[kd])
        var cell = first + (r * 31) % count
        for (guard in 0 until count) { if (!st.cellDead[cell]) break; cell = first + (cell - first + 1) % count }
        callNs[0][r] = timeOf { if (!st.cellDead[cell]) world.kill(cell) }; afterNs[0][r] = timeOf { world.step() }

        val ec = world.edgeCount
        var e = ((r.toLong() * 104729L) % ec).toInt()
        for (guard in 0 until ec) { if (!world.isEdgeDead(e)) break; e = (e + 1) % ec }
        callNs[1][r] = timeOf { if (!world.isEdgeDead(e)) world.killEdge(e) }; afterNs[1][r] = stepTimed(r, 1)

        if (nextBirth < order.size) {
            val c = world.bodyFirst(ids[grow]) + order[nextBirth++]
            callNs[2][r] = timeOf { world.activate(c) }
        }
        afterNs[2][r] = timeOf { world.step() }

        val fx = minX + (maxX - minX) * ((r * 37) % 100) / 100f; val fy = maxY + 4 * freeRadius
        var id = -1
        callNs[3][r] = timeOf { id = world.addFree(fx, fy, freeRadius) }; afterNs[3][r] = timeOf { world.step() }
        val drop = lastFree; lastFree = id
        callNs[4][r] = timeOf { if (drop >= 0) world.removeFree(drop) }; afterNs[4][r] = timeOf { world.step() }

        val kr = pickBody(r, 1, grow, bodies.size)
        if (midAppend) {
            // Копия тела kr — пока в списках записи погибших этого круга; потом прежний экземпляр удаляется, и мир
            // уплотняется, если набралось.
            var fresh = -1
            val copy = copyOf(kr)
            callNs[7][r] = timeOf { fresh = world.addBody(copy) }
            if (r >= from) for (k in appendParts.indices) appendParts[k] += world.appendPartNs(k)
            afterNs[7][r] = stepTimed(r, 2)
            callNs[5][r] = timeOf { world.removeBody(ids[kr]) }; afterNs[5][r] = timeOf { world.step() }
            ids[kr] = fresh
            callNs[6][r] = compactTimed(r); afterNs[6][r] = stepTimed(r, 3)
        } else {
            callNs[5][r] = timeOf { world.removeBody(ids[kr]) }; afterNs[5][r] = timeOf { world.step() }
            callNs[6][r] = compactTimed(r); afterNs[6][r] = stepTimed(r, 3)
            val copy = copyOf(kr)
            callNs[7][r] = timeOf { ids[kr] = world.addBody(copy) }
            if (r >= from) for (k in appendParts.indices) appendParts[k] += world.appendPartNs(k)
            afterNs[7][r] = stepTimed(r, 2)
        }

        hash = CrowdScene.hash(hash, st.n, st.px, st.py, st.vx, st.vy)
    }

    fun med(a: LongArray) = a.copyOfRange(from, a.size).sorted().let { it[it.size / 2] } / 1e6
    fun worst(a: LongArray) = a.copyOfRange(from, a.size).max() / 1e6
    val quiet = med(quietNs)
    println("EVENT движок=$engine мир: частиц=${st.n} тел=${bodies.size} воркеров=$workers кругов=$rounds порядок=${if (midAppend) "mid" else "old"} копия=$newAt уплотнение=${if (autoCompact) "auto" else "явное"} острова=${config["ISLANDS"] ?: "по умолчанию"} простой=${idleMs}мс шаг без событий: медиана %.2f мс".format(quiet))
    if (idleMs > 0) println("EVENT простой %d мс   шаг после: медиана %.2f, прибавка %.2f мс".format(idleMs, med(idleNs), med(idleNs) - quiet))
    for (k in names.indices) {
        println("EVENT %-18s вызов: медиана %.3f худшее %.3f мс | шаг после: медиана %.2f, прибавка %.2f мс".format(
            names[k], med(callNs[k]), worst(callNs[k]), med(afterNs[k]), med(afterNs[k]) - quiet))
    }
    val parts = io.github.some_example_name.physics.DBG_APPEND_PARTS
    val measured = rounds - from
    println("EVENT_PARTS дописывание " + parts.indices.joinToString("; ") { "%s %.2f".format(parts[it], appendParts[it] / 1e6 / measured) })
    // Имена частей уплотнения — как compactNames у EventCostBench (места lap в compactWorld).
    val compactNames = arrayOf("разрывы", "карты и описание", "массивы и списки", "топология", "контур и поверхность",
        "сон и пределы", "контакты", "решатель")
    val sub = io.github.some_example_name.physics.DBG_COMPACT_SUBPARTS
    val blk = io.github.some_example_name.physics.DBG_BLOCK_BUILD_PARTS
    val cm = maxOf(1, compactMeasured)
    println("EVENT_PARTS уплотнение " + compactNames.indices.joinToString("; ") { "%s %.2f".format(compactNames[it], compactParts[it] / 1e6 / cm) })
    println("EVENT_SUBPARTS уплотнение " + sub.indices.joinToString("; ") { "%s %.2f".format(sub[it], compactSub[it] / 1e6 / cm) })
    val tr = io.github.some_example_name.physics.DBG_BLOCK_TRANSFER_PARTS
    if (transferParts.any { it > 0L }) {
        println("EVENT_TRANSFERPARTS уплотнение " + tr.indices.joinToString("; ") { "%s %.2f".format(tr[it], transferParts[it] / 1e6 / cm) })
    } else {
        println("EVENT_BLOCKPARTS уплотнение " + blk.indices.joinToString("; ") { "%s %.2f".format(blk[it], blockParts[it] / 1e6 / cm) })
    }
    if (stepOn) for ((ci, cat) in stepCats.withIndex()) {
        val s = stepSums[ci]
        println("EVENT_STEPPARTS $cat " + stepNames.indices.joinToString("; ") { "%s %.2f".format(stepNames[it], s[it] / 1e6 / measured) } +
            "; раскраска %.2f".format(s[stepNames.size] / 1e6 / measured))
    }
    if (stepOn) for ((ci, cat) in stepCats.withIndex()) {
        val s = ctSums[ci]
        println("EVENT_STEPCT $cat " + ctNames.indices.joinToString("; ") { "%s %.2f".format(ctNames[it], s[it] / 1e6 / measured) })
    }
    // По подшагам: медиана по кругам времени подшага, мс (у «после простоя» — только при EVENT_IDLE_MS).
    if (stepOn && subCount > 0) for ((ci, cat) in stepCats.withIndex()) {
        val rs = subRounds[ci]
        if ((from until rounds).all { r -> rs[r].all { it == 0L } }) continue
        println("EVENT_SUBSTEPS $cat " + (0 until subCount).joinToString(" ") { k ->
            "%.2f".format(med(LongArray(rounds) { r -> rs[r][k] }))
        })
    }
    println("EVENT_HASH %016x".format(hash))
}

/** Тело в кругу [r]: номера 1…size−1 кроме растущего [skip]; [salt] разводит выбор для разных событий (как EventCostBench). */
private fun pickBody(r: Int, salt: Int, skip: Int, size: Int): Int {
    var k = 1 + (r * 7919 + salt * 4099) % (size - 1)
    if (k == skip) k = 1 + k % (size - 1)
    return k
}

private inline fun timeOf(block: () -> Unit): Long {
    val t = System.nanoTime(); block(); return System.nanoTime() - t
}

/** Клетки куска тела с клеткой 0 в порядке обхода связей в ширину (как EventCostBench). */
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
