package io.github.some_example_name.physics

import io.github.some_example_name.physics.rust.RustPhysics
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * ОТДАЧА КОСТИ В ПРЕДЕЛЕ ДЛИНЫ (BoneKicks.kt, bone_kicks.rs; закон с 01.12.2026, находка 44): Rust при 1, 2, 3 и 8
 * воркерах и Kotlin в одном потоке и с воркерами сверяются побитово каждый тик. Сцена обязана давать отдачу: кости
 * дёргают ударом, и их связи с тканью уходят за предел. Одна кость — внутри блока (отдачу копит и прикладывает поток
 * мира после проходов воркеров), другая — через границу блоков (её связи решают блоки обеих чётностей и шов), и
 * острова с откатом на разрыве (отдача тени до события гаснет).
 */
class RustBoneKickParityTest {
    @Before
    fun needLibrary() {
        assumeTrue("нет библиотеки физики Rust: ${RustPhysics.loadError}", RustPhysics.available)
    }

    private val workerCounts = intArrayOf(1, 2, 3, 8)

    /**
     * Тело 40×30 (блоки по CONSTRAINT_BLOCK_SIZE = 500). Предел длины — только у связей контура, поэтому кости у края:
     * 4×2 у нижнего края внутри первого блока и 2×8 у левого края через границу блоков (её связи решают блоки и шов).
     */
    private fun body(x0: Float, y0: Float): BodyDefinition {
        val cols = 40
        fun id(r: Int, c: Int) = r * cols + c
        val inner = IntArray(8) { id(it / 4, 5 + it % 4) }
        val seam = IntArray(16) { id(8 + it / 2, it % 2) }
        return RustScenes.lattice(cols, 30, x0 = x0, y0 = y0,
            muscles = listOf(IntArray(cols) { cols * 3 + it }, IntArray(cols) { cols * 26 + it }),
            bones = listOf(inner, seam))
    }

    private fun kickBones(p: RustScenes.Pair, first: Int, t: Int) {
        val (vx, vy) = if ((t / 30) % 2 == 0) 5f to -3f else -4f to 4f
        for (b in p.k.state.rigidBones) for (i in b) if (i >= first) {
            p.k.setVelocity(i, vx, vy); p.r.setVelocity(i, vx, vy); p.k.wake(i); p.r.wake(i)
        }
    }

    @Test
    fun kickedBonesInBlocksAndSeams() {
        for (w in workerCounts) for (kotlinWorkers in booleanArrayOf(false, true)) {
            RustScenes.Pair(RustScenes.withWorkers(w), kotlinWorkers = kotlinWorkers).use { p ->
                val b = body(1f, 1f)
                p.k.addBody(b); p.r.addBody(b)
                val blocks = p.k.state.constraintBlocks!!
                assertTrue("тело в один блок — швов нет: ${blocks.blockCount}", blocks.blockCount >= 2)
                val first = p.k.bodyFirst(0)
                for (t in 0 until 90) {
                    val v = if ((t / 10) % 2 == 0) 1f else 0f
                    p.k.setMuscleTarget(0, v); p.r.setMuscleTarget(0, v)
                    p.k.setMuscleTarget(1, 1f - v); p.r.setMuscleTarget(1, 1f - v)
                    if (t % 30 == 10) kickBones(p, first, t)
                    p.step("удар по костям, воркеров $w, Kotlin с воркерами $kotlinWorkers")
                }
                val st = p.k.state
                println("воркеров $w (Kotlin с воркерами $kotlinWorkers): отдач ${st.boneKickHits}, " +
                    "приложений ${st.boneKickBones}, клеток ${st.boneKickCells}")
                assertTrue("сцена не дала отдачи кости", st.boneKickHits > 0 && st.boneKickBones > 0)
            }
        }
    }

    @Test
    fun islandsWithKickedBonesAndRollback() {
        for (w in workerCounts) for (rollbackAll in booleanArrayOf(false, true)) {
            val config = PhysicsConfig(mapOf("ISLANDS" to "1", "ISLANDS_ROLLBACK_ALL" to (if (rollbackAll) "1" else "0"),
                "RB_WORKERS" to w.toString(), "RB_PARALLEL_MIN" to "0"))
            RustScenes.Pair(config, contacts = true).use { p ->
                val link = RustScenes.LINK
                val ids = ArrayList<Int>()
                // Кость у нижнего края (предел — только у связей контура): клетки 4…7 рядов 0 и 1.
                val bone = intArrayOf(4, 5, 6, 7, 16, 17, 18, 19)
                for (k in 0 until 4) {
                    val b = RustScenes.lattice(12, 10, x0 = 1f + k * 30f * link, y0 = 1f,
                        muscles = listOf(IntArray(12) { 36 + it }, IntArray(12) { 84 + it }),
                        bones = listOf(bone))
                    ids.add(p.k.addBody(b)); p.r.addBody(b)
                }
                var islandTicks = 0
                for (t in 0 until 70) {
                    val v = if ((t / 10) % 2 == 0) 1f else 0f
                    for (m in 0 until 8) { val s = if (m % 2 == 0) v else 1f - v; p.k.setMuscleTarget(m, s); p.r.setMuscleTarget(m, s) }
                    // Удар по кости одного тела — отдача; сильный удар по углу другого — разрыв и откат острова.
                    if (t % 20 == 5) for (k in ids.indices) {
                        val first = p.k.bodyFirst(ids[k])
                        if (k % 2 == 0) for (i in bone) {
                            p.k.setVelocity(first + i, 6f, -4f); p.r.setVelocity(first + i, 6f, -4f)
                            p.k.wake(first + i); p.r.wake(first + i)
                        } else for (c in 0 until 3) {
                            p.k.setVelocity(first + c, -9f, 7f); p.r.setVelocity(first + c, -9f, 7f)
                            p.k.wake(first + c); p.r.wake(first + c)
                        }
                    }
                    p.step("острова, отдача кости, воркеров $w, откат всех $rollbackAll")
                    if (p.k.state.islandsLastTick > 0) islandTicks++
                }
                val st = p.k.state
                println("острова, воркеров $w, откат всех $rollbackAll: тиков с островами $islandTicks, " +
                    "отдач ${st.boneKickHits}, приложений ${st.boneKickBones}, разрывов ${st.tornTotal}")
                assertTrue("Kotlin не взял островов — сцена не про них", islandTicks > 0 || rollbackAll)
                assertTrue("сцена не дала отдачи кости", st.boneKickHits > 0 && st.boneKickBones > 0)
            }
        }
    }

    /**
     * Откат острова посреди подшага: отдача, накопленная тенью до события, обязана погаснуть — иначе мир, считая остров
     * заново, получил бы её второй раз. Сверка Rust с Kotlin этого не видит (ошибка была бы у обоих), поэтому здесь
     * Kotlin с островами сверяется с Kotlin без них: острова битов не меняют. Удар по кости и в тот же тик удар по углу
     * того же тела — событие топологии в тени, пока у кости есть отдача.
     */
    @Test
    fun islandRollbackDropsPendingKicks() {
        fun world(islands: Boolean) = PhysicsWorld(PhysicsConfig(mapOf("ISLANDS" to (if (islands) "1" else "0"))),
            workers = null, scale = RustScenes.SCALE).apply { state.quiet = true; state.contactsOn = true }
        val a = world(islands = true); val b = world(islands = false)
        val link = RustScenes.LINK
        val bone = intArrayOf(4, 5, 6, 7, 16, 17, 18, 19)
        val ids = ArrayList<Int>()
        for (k in 0 until 4) {
            val body = RustScenes.lattice(12, 10, x0 = 1f + k * 30f * link, y0 = 1f,
                muscles = listOf(IntArray(12) { 36 + it }, IntArray(12) { 84 + it }), bones = listOf(bone))
            ids.add(a.addBody(body)); b.addBody(body)
        }
        for (t in 0 until 90) {
            if (t % 10 == 5) for (k in ids.indices) {
                val first = a.bodyFirst(ids[k])
                // Угол — соседняя с костью клетка нижнего края (8, правее кости): разрыв рядом с костью, у которой отдача.
                val corner = if (k % 2 == 0) first + 8 else first
                for (w in arrayOf(a, b)) {
                    for (i in bone) { w.setVelocity(first + i, 6f, -4f); w.wake(first + i) }
                    w.setVelocity(corner, -60f, 45f); w.wake(corner)
                }
            }
            a.step(DT); b.step(DT)
            val diff = RustDigest.firstDifference(RustDigest.of(a.state), RustDigest.of(b.state), RustDigest.ignoredFor(a.state))
            if (diff != null) throw AssertionError("острова против мира, тик $t: $diff")
        }
        val st = a.state
        println("острова против мира: откатов островов ${st.islandAborts}, костей с отдачей, погашенной откатом, " +
            "${st.boneKickDrops}, отдач ${st.boneKickHits}, приложений ${st.boneKickBones}")
        assertTrue("событий в островах не было — откатов нет", st.islandAborts > 0)
        assertTrue("откат не застал отдачи кости — путь не проверен", st.boneKickDrops > 0)
        assertTrue("сцена не дала отдачи кости", st.boneKickHits > 0)
    }
}
