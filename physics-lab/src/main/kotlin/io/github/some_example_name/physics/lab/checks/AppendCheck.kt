package io.github.some_example_name.physics.lab.checks

import io.github.some_example_name.physics.BodyDefinition
import io.github.some_example_name.physics.BodyState
import io.github.some_example_name.physics.PhysicsWorld
import io.github.some_example_name.physics.WorldScale
import io.github.some_example_name.physics.lab.io.PlayerLog
import io.github.some_example_name.physics.lab.io.SceneFile
import io.github.some_example_name.physics.lab.session.DemoSettings
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * ОРАКУЛ ДОПИСЫВАНИЯ ТЕЛ (этап A2.2): мир, загруженный набором тел разом, и мир, где
 * первое тело загружено, а остальные дописаны по одному (PhysicsWorld.addBody), с теми
 * же постоянными мира, обязаны быть побитово одним миром — сразу и на каждом тике.
 *
 * Сравниваются хэш позиций и скоростей на каждом тике и скрытое состояние (поля
 * решателя, топология, контакты, контур, сон, блоки) — в начале и раз в 16 тиков.
 * Расхождение печатается именами полей: так видно, какая структура дописалась не так.
 *
 * Запуск: AppendCheck <сцена.scene> [тиков] [sleep]
 */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.ROOT)
    val bodies = SceneFile.loadBodies(args.getOrElse(0) { "docs/physics/scenes/showcase-30k.scene" })
    val ticks = args.getOrNull(1)?.toIntOrNull() ?: 300
    val sleep = args.getOrNull(2) == "sleep"
    val combined = bodies.reduce { a, b -> a.concat(b) }
    val scale = WorldScale.of(combined)
    val config = DemoSettings.fromEnvironment()
    val whole = PhysicsWorld(config, scale = scale).apply { state.quiet = true; load(combined); reset() }
    var appendNs = 0L; var appendMax = 0L; var lastNs = 0L
    val parts = PhysicsWorld(config, scale = scale).apply {
        state.quiet = true
        for ((k, b) in bodies.withIndex()) {
            val t0 = System.nanoTime()
            addBody(b)
            val dt = System.nanoTime() - t0
            if (k > 0) { appendNs += dt; if (dt > appendMax) appendMax = dt; lastNs = dt }
        }
    }
    if (bodies.size > 1) println("APPEND cost: mean %.2f ms, max %.2f ms, last (largest world) %.2f ms".format(
        appendNs / 1e6 / (bodies.size - 1), appendMax / 1e6, lastNs / 1e6))
    whole.sleepOn = sleep; parts.sleepOn = sleep
    println("APPEND bodies=${bodies.size} particles=${combined.count} sleep=$sleep")
    fun compareHidden(label: String): Boolean {
        val a = stateSnapshot(whole.state); val b = stateSnapshot(parts.state)
        val diff = (a.keys + b.keys).filter { a[it] != b[it] }.sorted()
        if (diff.isNotEmpty()) { println("APPEND hidden mismatch at $label: $diff"); return false }
        return true
    }
    var ok = compareHidden("start")
    val period = 40; val duty = 20
    for (tick in 0 until ticks) {
        if (!ok) break
        val on = if (tick % period < duty) 1.0 else 0.0
        whole.setAllMuscleTargets(on.toFloat()); parts.setAllMuscleTargets(on.toFloat())
        whole.step(); parts.step()
        val ha = PlayerLog.stateHash(whole.particleCount, whole.x, whole.y, whole.vx, whole.vy)
        val hb = PlayerLog.stateHash(parts.particleCount, parts.x, parts.y, parts.vx, parts.vy)
        if (ha != hb) { println("APPEND positions diverged at tick ${tick + 1}"); ok = compareHidden("tick ${tick + 1}"); ok = false }
        else if ((tick + 1) % 16 == 0) ok = compareHidden("tick ${tick + 1}")
    }
    println(if (ok) "APPEND OK: $ticks тиков, состояние побитово одно" else "APPEND FAILED")
    if (!ok) kotlin.system.exitProcess(1)
}

/** Поля решателя, входящие в будущие тики (тот же список, что у RefactorCheck). */
private val fields = ("n px py prevX prevY vx vy invMass restInvMass matchWeight " +
    "radius isFree probe probeAngle cellDead deadCount conCount conA conB conRest conMuscle " +
    "bendCount bendA bendB bendRest bendLevel boundCount boundOpp boundA boundB " +
    "organismOf organismCount organismSize organismMass flowVX flowVY " +
    "lnkA lnkB lnkCount triA triB triC triRestArea2 triCount lnkEdge triId conEdge conOfEdge " +
    "triMuscle rigidBones boneOf boneRestQx boneRestQy muscleOf muscleActivation muscleTarget " +
    "muscleScaleOf muscleActivationPrev conHold triHold linkTorn conDead tearsPending " +
    "tearQueue tearQueueN tornTotal sweepBackwards trapTicks trapOrg foldTicks " +
    "contactsOn bonesRigid tearingOn sleepAnchorX sleepAnchorY " +
    "cellUnborn conGrowTarget triGrowTarget growEdges growEdgeN growTris growTriN").split(' ')

/**
 * Живая длина рабочих списков решателя: поле → поле с числом записей. За длиной — ёмкость (Capacity.kt) и остатки сдвигов
 * на месте (упаковка по месту и уплотнение, 28–29.11.2026): у двух миров с разной историей они разные, а на следующие тики
 * не влияют — новое тело пишет свои записи само. До 30.11 сверка шла с отбросом хвоста нулей, и CompactCheck падал на
 * этих хвостах.
 */
internal val liveOf: Map<String, String> = buildMap {
    for (f in "conA conB conRest conMuscle conEdge conHold linkTorn conDead conGrowTarget".split(' ')) put(f, "conCount")
    for (f in "triA triB triC triRestArea2 triId triMuscle triHold triGrowTarget".split(' ')) put(f, "triCount")
    for (f in "lnkA lnkB lnkEdge".split(' ')) put(f, "lnkCount")
    for (f in "bendA bendB bendRest bendLevel".split(' ')) put(f, "bendCount")
    for (f in "boundA boundB boundOpp".split(' ')) put(f, "boundCount")
    put("growEdges", "growEdgeN"); put("growTris", "growTriN"); put("tearQueue", "tearQueueN")
}

/** Вложенные массивы по месту с живой частью до поля count своего объекта (контур и пары вершин, LocalBoundaryConstraints). */
private val nestedLiveOf: Set<String> = buildSet {
    for (f in "a b opposite orientation edgeAt".split(' ')) add("localBoundary.$f")
    for (p in listOf("bend", "flap")) for (f in "a b rest owner next prev".split(' ')) add("localBoundary.$p.$f")
}

/** Строки касаний по клетке: массив → (начала строк, концы строк) того же объекта. */
private val contactRows: Map<String, Pair<String, String>> = mapOf(
    "contacts.adj" to ("adjStart" to "adjEnd"),
    "contacts.bndOther" to ("bndStart" to "bndEnd"),
    "contacts.bndOpp" to ("bndStart" to "bndEnd"),
)

/** Первые [count] элементов массива [v] (короче — весь). */
internal fun liveCopy(v: Any, count: Int): Any = when (v) {
    is IntArray -> v.copyOf(minOf(count, v.size))
    is FloatArray -> v.copyOf(minOf(count, v.size))
    is BooleanArray -> v.copyOf(minOf(count, v.size))
    is ByteArray -> v.copyOf(minOf(count, v.size))
    is LongArray -> v.copyOf(minOf(count, v.size))
    else -> v
}

/**
 * Снимок состояния решателя по отражению: поля из списка (по живой длине, а не по
 * ёмкости — ёмкость массивов у двух миров законно разная) и вложенные объекты
 * топологии, контактов, контура, сна и блоков.
 */
internal fun stateSnapshot(state: BodyState): Map<String, Long> {
    val result = sortedMapOf<String, Long>()
    fun field(owner: Any, name: String): Any? {
        var c: Class<*>? = owner.javaClass
        while (c != null) {
            try { return c.getDeclaredField(name).apply { isAccessible = true }.get(owner) } catch (_: NoSuchFieldException) {}
            c = c.superclass
        }
        return Unit
    }
    for (name in fields) {
        val v = field(state, name)
        if (v === Unit) continue
        val count = liveOf[name]?.let { field(state, it) as Int }
        result[name] = digestLive(if (count != null && v != null) liveCopy(v, count) else v, state)
    }
    fun nested(prefix: String, value: Any?, depth: Int) {
        if (value == null || depth > 3) return
        for (f in value.javaClass.declaredFields.sortedBy { it.name }) {
            if (Modifier.isStatic(f.modifiers) || f.name.startsWith("dbg") || f.name.startsWith("option") ||
                f.name.contains("Ns") || f.name.startsWith("time") || f.name.startsWith("profile") ||
                f.name.startsWith("parallel") || f.name == "shards" || f.name == "workers" ||
                // Счётчики разбора: у мира с дописанными телами законно другие.
                f.name.endsWith("Total") || f.name.contains("Rebuilds") ||
                // Черновики сборки (reconfigure: степени и смежность по связям — пишутся до чтения) и счётчик правок — не
                // состояние мира.
                f.name == "cfgDeg" || f.name == "cfgAdj" || f.name == "version" ||
                // Ссылки контура на раскладку блоков решателя: она сверяется по живому составу (blocksDigest), а не по
                // сырым массивам — с переносом при уплотнении это массивы прежней раскладки (30.11.2026).
                f.name == "blockLayout" || f.name == "blockIndex") continue
            f.isAccessible = true
            val v = f.get(value) ?: continue
            val key = "$prefix.${f.name}"
            // Список со счётчиком рядом (поле «имяN», например contacts.pending и pendingN): живая часть — до счётчика, за
            // ним остатки прошлых подшагов (30.11.2026; счётчик сверяется отдельно).
            val live = (v as? IntArray)?.let { arr -> liveCounter(value, f.name)?.let { arr.copyOf(minOf(it, arr.size)) } }
            if (live != null) { result[key] = digestLive(live, state); continue }
            // Места контура и пары вершин — до числа мест (count того же объекта): место за ним пусто, а остаток в нём —
            // от прежних мест, ушедших по «последний на место удалённого» (30.11.2026, контур переносом при уплотнении).
            if (v.javaClass.isArray && key in nestedLiveOf) {
                result[key] = digestLive(liveCopy(v, field(value, "count") as Int), state); continue
            }
            // Строки смежности и контура касаний — массивы поверхности (attachSurface): по живым частям строк клеток, места
            // строки за концом не читаются, а при уплотнении на месте там остатки (LocalSurface.compactInPlace, 30.11.2026).
            val rows = contactRows[key]
            if (rows != null && v is IntArray) {
                val starts = field(value, rows.first) as IntArray; val ends = field(value, rows.second) as IntArray
                val cells = (field(value, "n") as Int)
                val live = ArrayList<Int>()
                for (c in 0 until cells) { for (s in starts[c] until ends[c]) live.add(v[s]); live.add(-7) }
                result[key] = digestLive(live.toIntArray(), state); continue
            }
            if (v is Number || v is Boolean || v.javaClass.isArray) {
                if (v is Array<*> && v.isNotEmpty() && v[0] !is DoubleArray && v[0] !is FloatArray && v[0] !is IntArray) continue
                result[key] = digestLive(v, state)
            } else if (v.javaClass.packageName.startsWith("io.github.some_example_name") && v !is BodyDefinition) {
                nested(key, v, depth + 1)
            }
        }
    }
    nested("baked", field(state, "baked"), 0)
    nested("contacts", field(state, "contacts"), 0)
    nested("localBoundary", state.localBoundary, 0)
    nested("sleep", state.sleep, 0)
    blocksDigest(state)?.let { result.putAll(it) }
    return result
}

/**
 * Раскладка блоков решателя по живому составу (30.11.2026): разбиение частиц, швы, прогоны, «в один поток», бодрствующие и
 * состав с порядком каждого набора — живые записи (погибших полная сборка и дописывание кладут по-разному, решатель их
 * пропускает; см. BlockAppendOracleTest). Сырые массивы — с переносом при уплотнении это массивы прежней раскладки, их
 * ёмкость и остатки за живой частью — история, — не сверяются.
 */
private fun blocksDigest(st: BodyState): Map<String, Long>? {
    // Поле решателя внутреннее (internal) — по отражению, как остальные.
    val cb = BodyState::class.java.getDeclaredField("constraintBlocks").apply { isAccessible = true }.get(st)
        as io.github.some_example_name.physics.ConstraintBlocks? ?: return null
    val out = sortedMapOf<String, Long>()
    var h = 1125899906842597L
    fun mix(v: Long) { h = (h xor v) * -7046029254386353131L }
    fun mix(v: Int) = mix(v.toLong())
    fun part(name: String, body: () -> Unit) { h = 1125899906842597L; body(); out["blocks.$name"] = h }
    part("partition") {
        mix(cb.blockCount); mix(cb.seam); mix(cb.buckets)
        for (i in 0 until st.n) mix(cb.particleBlock[i])
        for (b in 0..cb.blockCount) mix(cb.firstParticle[b])
        for (b in 0 until cb.blockCount) { mix(cb.seamBucket[b]); mix(cb.bodyRunOf[b]) }
    }
    part("serial") { for (b in 0 until cb.blockCount) mix(if (cb.serialBlock[b]) 1 else 0) }
    part("awake") { for (b in 0 until cb.blockCount) mix(cb.awake[b]) }
    val liveCon = { c: Int -> !st.conDead[c] }
    val liveTri = { t: Int -> st.baked.triAlive[st.triId[t]] }
    fun dense(d: io.github.some_example_name.physics.DenseBlockIndex, live: (Int) -> Boolean) {
        for (b in 0 until cb.buckets) {
            for (s in d.start[b] until d.start[b] + d.count[b]) { val id = d.items[s]; if (id >= 0 && live(id)) mix(id) }
            mix(-7)
        }
    }
    fun linked(x: io.github.some_example_name.physics.BlockIndex, live: (Int) -> Boolean = { true }) {
        for (b in 0 until cb.buckets) { var c = x.head[b]; while (c >= 0) { if (live(c)) mix(c); c = x.next[c] }; mix(-7) }
    }
    part("links") { dense(cb.links, liveCon) }; part("areas") { dense(cb.areas, liveTri) }
    part("limits") { linked(cb.limits, liveCon) }; part("bones") { linked(cb.bones) }; part("bends") { linked(cb.bends) }
    part("flaps") { linked(cb.flaps) }; part("edges") { linked(cb.edges) }
    return out
}

/** Счётчик живой части списка [name] у [owner] — целое поле «[name]N» того же класса, если оно есть. */
private fun liveCounter(owner: Any, name: String): Int? {
    var c: Class<*>? = owner.javaClass
    while (c != null) {
        val f = try { c.getDeclaredField(name + "N") } catch (_: NoSuchFieldException) { null }
        if (f != null && f.type == Int::class.javaPrimitiveType) return f.apply { isAccessible = true }.getInt(owner)
        c = c.superclass
    }
    return null
}

/**
 * Хэш значения. Массивы — без длины: у мира с дописанными телами массивы ровно по
 * числу частиц, у загруженного разом — тоже, но рабочие списки (связи после разрывов)
 * могут иметь разную ёмкость при одном и том же содержимом. Хвост нулей не меняет хэш.
 */
private fun digestLive(value: Any?, state: BodyState): Long {
    var hash = 1125899906842597L
    fun mix(v: Long) { hash = (hash xor v) * -7046029254386353131L }
    fun trim(size: Int, isZero: (Int) -> Boolean): Int { var s = size; while (s > 0 && isZero(s - 1)) s--; return s }
    fun visit(v: Any?) {
        when (v) {
            null -> mix(-1)
            is Double -> mix(v.toRawBits())
            is Float -> mix(v.toRawBits().toLong())
            is Number -> mix(v.toLong())
            is Boolean -> mix(if (v) 1 else 0)
            is DoubleArray -> for (i in 0 until trim(v.size) { v[it] == 0.0 }) mix(v[i].toRawBits())
            is FloatArray -> for (i in 0 until trim(v.size) { v[it] == 0f }) mix(v[i].toRawBits().toLong())
            is IntArray -> for (i in 0 until trim(v.size) { v[it] == 0 || v[it] == -1 }) mix(v[i].toLong())
            is LongArray -> for (i in 0 until trim(v.size) { v[it] == 0L }) mix(v[i])
            is ByteArray -> for (i in 0 until trim(v.size) { v[it].toInt() == 0 }) mix(v[i].toLong())
            is BooleanArray -> for (i in 0 until trim(v.size) { !v[it] }) mix(if (v[i]) 1 else 0)
            is Array<*> -> { mix(v.size.toLong()); for (x in v) visit(x) }
            else -> mix(v.hashCode().toLong())
        }
    }
    visit(value)
    return hash
}
