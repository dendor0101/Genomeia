package io.github.some_example_name.physics

import org.junit.Assert.*
import org.junit.Test

/**
 * СОБЫТИЕ В ОДНОМ ТЕЛЕ НЕ ТРОГАЕТ ДАЛЬНИЕ ТЕЛА — НИ С ОСТРОВАМИ, НИ БЕЗ НИХ (01.12.2026, находка 28.11 «острова и весь
 * мир расходятся на тике с событием»).
 *
 * IslandsTest проверяет откат острова с разрывом, но соседи там — одиночные квадраты без касаний: что бы событие ни
 * задело у мира целиком, им всё равно. Здесь у соседей касания: пары квадратов налетают друг на друга (отскок, пары,
 * CCD), а у пары события посреди тика разрыв, гибель клеток глубоким касанием или пробуждение спящего касанием.
 *
 * Две проверки:
 *  - «весь мир» (ISLANDS=0) с событием и без него — у соседей те же биты после каждого тика: событие местное;
 *  - мир без островов и с ними (ISLANDS=1) — те же биты всего мира после каждого тика: выбор режима по замеру времени
 *    (IslandChooser) не меняет того, что получится, и повтор .bug на другой машине идёт так же.
 *
 * Нашла она глобальный признак contactsStale: гибель клеток разорванного квадрата на подшаге 5 снимала отскок у
 * касаний всего мира, а остров соседей свой отскок делал (скорость клетки соседа 3.186 без островов и 3.129 с ними).
 * Теперь устаревают касания только задетых организмов (BoundaryContacts.markStaleOrganisms).
 */
class IslandEventsTest {
    private fun square(width: Int, shiftX: Float, shiftY: Float): BodyDefinition {
        val n = width * width
        val triangles = ArrayList<IntArray>(); val edges = linkedSetOf<Pair<Int, Int>>()
        fun tri(a: Int, b: Int, c: Int) {
            triangles.add(intArrayOf(a, b, c))
            for ((i, j) in arrayOf(a to b, b to c, c to a)) edges.add(minOf(i, j) to maxOf(i, j))
        }
        for (r in 0 until width - 1) for (c in 0 until width - 1) {
            val a = r * width + c; tri(a, a + 1, a + width); tri(a + 1, a + width + 1, a + width)
        }
        return BodyDefinition(FloatArray(n) { (it % width) + shiftX }, FloatArray(n) { (it / width) + shiftY },
            FloatArray(n) { 0.5f }, BooleanArray(n), BooleanArray(n),
            edges.map { it.first }.toIntArray(), edges.map { it.second }.toIntArray(),
            triangles.map { it[0] }.toIntArray(), triangles.map { it[1] }.toIntArray(), triangles.map { it[2] }.toIntArray(),
            FloatArray(triangles.size) { 1f }, emptyArray(), emptyArray(), 1f)
    }

    /** Тела 0 и 1 — пара события в начале координат; дальше PAIRS пар соседей, каждая далеко от остальных (свой остров). */
    private fun scene(): BodyDefinition {
        val span = (WIDTH - 1).toFloat()
        var all = square(WIDTH, 0f, 0f).concat(square(WIDTH, span + EVENT_GAP, 0f))
        for (k in 1..PAIRS) {
            // Зазоры разные — касания соседей приходятся на разные подшаги.
            val gap = 0.85f + 0.03f * k
            all = all.concat(square(WIDTH, k * FAR, 0f)).concat(square(WIDTH, k * FAR + span + gap, 0.2f * k))
        }
        return all
    }

    private class Run(val ticks: List<FloatArray>, val islandTicks: Int, val aborts: Long, val deadCells: Int,
                      val wokenByTouch: Boolean)

    private fun ticksOf(event: String) = if (event.startsWith("wake")) WAKE_TICKS else TICKS

    private fun run(islands: Boolean, event: String): Run {
        val cfg = HashMap<String, String>()
        cfg["RB_PARALLEL_MIN"] = "1"
        cfg["ISLANDS"] = if (islands) "1" else "0"
        val world = PhysicsWorld(PhysicsConfig(cfg), workers = PhysicsWorkers.shared(4))
        world.state.quiet = true
        world.load(scene())
        world.reset()
        val st = world.state
        val per = WIDTH * WIDTH
        // Соседи: квадраты пары летят друг на друга.
        for (k in 1..PAIRS) {
            val a = (2 * k) * per; val b = a + per
            for (i in a until b) st.vx[i] = NEIGHBOR_SPEED
            for (i in b until b + per) st.vx[i] = -NEIGHBOR_SPEED
        }
        if (event == "tear") {
            // Первый квадрат пары события: половины разведены — связи посередине рвутся в первом же подшаге, клетки
            // гибнут в подшагах 4–6 (их касания у задетых организмов устаревают).
            for (i in 0 until per) st.px[i] += if (i % WIDTH < WIDTH / 2) -TEAR_GAP else TEAR_GAP
        }
        var islandTicks = 0
        var asleepBefore = false
        val out = ArrayList<FloatArray>()
        repeat(ticksOf(event)) { t ->
            // Гибель: перед тиком EVENT_TICK (острова уже есть) второй квадрат пары события вдвигается в первый глубже
            // порога гибели (KILL_DEPTH): клетки гибнут в первых подшагах.
            if (event == "kill" && t == EVENT_TICK) for (i in per until 2 * per) st.px[i] -= EVENT_GAP + 0.6f
            // В тик события соседи вплотную и снова налетают друг на друга: их касания сближаются в тех же подшагах,
            // где идёт событие (отскок, CCD, пары). Для пробуждения — каждый тик (соседи не засыпают).
            if (t == EVENT_TICK || event.startsWith("wake")) press(world, per)
            // Пробуждение: пара события за WAKE_TICK тиков в покое уснула; второй квадрат будят и толкают к первому —
            // касание будит спящий (noteSleepContacts: пробуждение и вторая подготовка касаний посреди подшага).
            if (event == "wake" && t == WAKE_TICK) {
                asleepBefore = st.sleep.isAsleep(st.organismOf[0])
                for (i in per until 2 * per) world.wake(i)
                for (i in per until 2 * per) st.vx[i] = -NEIGHBOR_SPEED
            }
            world.step()
            if (st.islandsLastTick > 0) islandTicks++
            val n = st.n
            out.add(st.px.copyOf(n) + st.py.copyOf(n) + st.vx.copyOf(n) + st.vy.copyOf(n))
        }
        var dead = 0
        for (i in 0 until st.n) if (st.cellDead[i]) dead++
        return Run(out, islandTicks, st.islandAborts, dead, asleepBefore && !st.sleep.isAsleep(st.organismOf[0]))
    }

    /** Пары соседей вплотную (крайние столбцы на NEIGHBOR_GAP) и навстречу друг другу; спящих — будить. */
    private fun press(world: PhysicsWorld, per: Int) {
        val st = world.state
        for (k in 1..PAIRS) {
            val a = (2 * k) * per; val b = a + per
            for (i in a until b + per) world.wake(i)
            var maxA = -1e9f; var minB = 1e9f
            for (i in a until b) maxA = maxOf(maxA, st.px[i])
            for (i in b until b + per) minB = minOf(minB, st.px[i])
            val shift = maxA + NEIGHBOR_GAP - minB
            for (i in b until b + per) { st.px[i] += shift; st.prevX[i] += shift }
            for (i in a until b) st.vx[i] = NEIGHBOR_SPEED
            for (i in b until b + per) st.vx[i] = -NEIGHBOR_SPEED
        }
    }

    /** Первое различие по тикам, начиная с частицы [from] (только дальние тела) или по всему миру. */
    private fun firstDiff(a: Run, b: Run, from: Int = 0): String? {
        for (t in a.ticks.indices) {
            val x = a.ticks[t]; val y = b.ticks[t]
            if (x.size != y.size) return "тик $t: разное число частиц"
            val n = x.size / 4
            for (k in x.indices) {
                if (k % n < from || x[k].toRawBits() == y[k].toRawBits()) continue
                val i = k % n
                return "тик $t, частица $i (тело ${i / (WIDTH * WIDTH)}), ${arrayOf("x", "y", "vx", "vy")[k / n]}: ${x[k]} и ${y[k]}"
            }
        }
        return null
    }

    private fun checkIslands(event: String) {
        val off = run(islands = false, event = event)
        val on = run(islands = true, event = event)
        println("$event: тиков с островами ${on.islandTicks} из ${ticksOf(event)}, откатов ${on.aborts}, " +
            "погибших клеток ${off.deadCells} / ${on.deadCells}, разбужен касанием ${off.wokenByTouch} / ${on.wokenByTouch}")
        assertTrue("островов почти нет (${on.islandTicks} тиков) — проверка пустая", on.islandTicks >= ticksOf(event) / 2)
        when (event) {
            "tear" -> assertTrue("событий в острове не было — откат не проверен", on.aborts > 0)
            "kill" -> {
                assertTrue("событий в острове не было — откат не проверен", on.aborts > 0)
                assertTrue("клетки не погибли — гибель не проверена", off.deadCells > 0)
            }
            "wake" -> assertTrue("спящий не уснул или не разбужен касанием — пробуждение не проверено", off.wokenByTouch)
        }
        assertNull("$event: острова и весь мир разошлись", firstDiff(off, on))
    }

    @Test fun killInOneIslandDoesNotTouchOthers() = checkIslands("kill")

    @Test fun tearInOneIslandDoesNotTouchOthers() = checkIslands("tear")

    @Test fun wakeByTouchDoesNotTouchOthers() = checkIslands("wake")

    @Test fun noEventIslandsGiveTheSameWorld() = checkIslands("none")

    /** «Весь мир»: событие у пары события не меняет ни бита у дальних соседей — ни разрыв, ни гибель, ни пробуждение. */
    @Test fun eventsAreLocalInTheWholeWorld() {
        val from = 2 * WIDTH * WIDTH
        for (event in arrayOf("tear", "kill", "wake")) {
            val quiet = run(islands = false, event = if (event == "wake") "wake-none" else "none")
            val loud = run(islands = false, event = event)
            assertNull("$event задел дальние тела", firstDiff(quiet, loud, from))
        }
    }

    private companion object {
        const val WIDTH = 7
        const val PAIRS = 5
        const val FAR = 60f
        const val TEAR_GAP = 1.0f
        /** Зазор между квадратами пары события по x (между крайними столбцами: 1.6 — касания нет). */
        const val EVENT_GAP = 1.6f
        const val EVENT_TICK = 3
        /** Соседи в тик события: зазор между крайними столбцами (касание — ближе ~0.42) и скорость навстречу, клеток в секунду. */
        const val NEIGHBOR_GAP = 0.6f
        const val NEIGHBOR_SPEED = 6.0f
        const val TICKS = 30
        /** Пробуждение: пара события засыпает за SLEEP_TICKS покоя; толчок после, касание — через несколько тиков. */
        const val WAKE_TICK = 75
        const val WAKE_TICKS = 100
    }
}
