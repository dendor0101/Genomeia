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
    // Порядок круга: old — удаление, уплотнение, потом новое тело (как было до 29.11, числа RUST_PORT.md 28.11);
    // mid — новое тело посреди разрывов круга, до удаления и уплотнения (как EventCostBench основной сессии с 29.11:
    // так в игре — рождение организма, пока в списках лежат записи погибших; уплотнение перед ним — редкость).
    val midAppend = when (val o = args.getOrNull(4) ?: "old") { "old" -> false; "mid" -> true; else -> error("порядок: old или mid, а не $o") }
    require(bodies.size >= 3) { "нужно хотя бы три тела: растущее, удаляемое и прочие" }
    RustEngine.preferRust = engine == "rust"
    val pool = if (workers > 1) PhysicsWorkers.shared(workers) else null
    val world = PhysicsWorld(PhysicsConfig(DemoSettings.fromEnvironment().snapshot()), workers = pool,
        scale = WorldScale.of(bodies[0]))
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
    fun compactTimed(r: Int): Long {
        var done = false
        val ns = timeOf { if (world.removedParticles > 0) { world.compact(); done = true } }
        if (done && r >= from) {
            compactMeasured++
            for (k in compactParts.indices) compactParts[k] += world.compactPartNs(k)
            for (k in compactSub.indices) compactSub[k] += world.compactSubPartNs(k)
            for (k in blockParts.indices) blockParts[k] += world.blockBuildPartNs(k)
            for (k in transferParts.indices) transferParts[k] += world.blockTransferPartNs(k)
        }
        return ns
    }
    var hash = CrowdScene.HASH_SEED
    repeat(5) { world.step() }
    for (r in 0 until rounds) {
        world.step()
        quietNs[r] = timeOf { world.step() }

        val kd = pickBody(r, 0, grow, bodies.size)
        val first = world.bodyFirst(ids[kd]); val count = world.bodyCount(ids[kd])
        var cell = first + (r * 31) % count
        for (guard in 0 until count) { if (!st.cellDead[cell]) break; cell = first + (cell - first + 1) % count }
        callNs[0][r] = timeOf { if (!st.cellDead[cell]) world.kill(cell) }; afterNs[0][r] = timeOf { world.step() }

        val ec = world.edgeCount
        var e = ((r.toLong() * 104729L) % ec).toInt()
        for (guard in 0 until ec) { if (!world.isEdgeDead(e)) break; e = (e + 1) % ec }
        callNs[1][r] = timeOf { if (!world.isEdgeDead(e)) world.killEdge(e) }; afterNs[1][r] = timeOf { world.step() }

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
            callNs[7][r] = timeOf { fresh = world.addBody(bodies[kr]) }
            if (r >= from) for (k in appendParts.indices) appendParts[k] += world.appendPartNs(k)
            afterNs[7][r] = timeOf { world.step() }
            callNs[5][r] = timeOf { world.removeBody(ids[kr]) }; afterNs[5][r] = timeOf { world.step() }
            ids[kr] = fresh
            callNs[6][r] = compactTimed(r); afterNs[6][r] = timeOf { world.step() }
        } else {
            callNs[5][r] = timeOf { world.removeBody(ids[kr]) }; afterNs[5][r] = timeOf { world.step() }
            callNs[6][r] = compactTimed(r); afterNs[6][r] = timeOf { world.step() }
            callNs[7][r] = timeOf { ids[kr] = world.addBody(bodies[kr]) }
            if (r >= from) for (k in appendParts.indices) appendParts[k] += world.appendPartNs(k)
            afterNs[7][r] = timeOf { world.step() }
        }

        hash = CrowdScene.hash(hash, st.n, st.px, st.py, st.vx, st.vy)
    }

    fun med(a: LongArray) = a.copyOfRange(from, a.size).sorted().let { it[it.size / 2] } / 1e6
    fun worst(a: LongArray) = a.copyOfRange(from, a.size).max() / 1e6
    val quiet = med(quietNs)
    println("EVENT движок=$engine мир: частиц=${st.n} тел=${bodies.size} воркеров=$workers кругов=$rounds порядок=${if (midAppend) "mid" else "old"} шаг без событий: медиана %.2f мс".format(quiet))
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
