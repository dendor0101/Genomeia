package io.github.some_example_name.old.editor.tutorial

import it.unimi.dsi.fastutil.ints.IntArrayList
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Противофаза мышц (знак сигнала по проводке) и задание со звёздочкой — сходство с рыбкой (TutorialLikeness). Без Gdx.
 */
class TutorialChallengeTest {

    // ------------------------------------------------------------ противофаза

    private fun snapshot(types: Array<String>, formulas: Array<String?>, a: FloatArray, c: FloatArray, vararg links: Pair<Int, Int>) =
        OrganismSnapshot(
            cellTypes = types,
            formulas = formulas,
            c = c,
            outgoing = Array(types.size) { from -> IntArrayList(links.filter { it.first == from }.map { it.second }) },
            a = a
        )

    /** Задание шага «Противофаза» из настоящего обучения. */
    private val antiphase = TutorialSteps.all.single { it.id == "antiphase" }.tasks
        .single { it.id == "antiphase" } as TutorialTask.Organism

    // 0 часы, 1 cos, 2 минус (y = -x), 3 мышца, 4 мышца
    private val types = arrayOf("neuron", "neuron", "neuron", "muscle", "muscle")
    private val formulas = arrayOf<String?>("time", "cos", "linear", "linear", "linear")
    private val a = floatArrayOf(1f, 5f, -1f, 1f, 1f)
    private val c = floatArrayOf(0f, 1f, 0f, 0f, 0f)

    @Test
    fun `противофаза — одна мышца от cos, другая через y = -x`() {
        val s = snapshot(types, formulas, a, c, 0 to 1, 1 to 3, 1 to 2, 2 to 4)
        val sign = s.polarityFrom(listOf(1)) { it == 2 }
        assertEquals(OrganismSnapshot.PLUS, sign[3])
        assertEquals(OrganismSnapshot.MINUS, sign[4])
        assertTrue(antiphase.check(s))
    }

    @Test
    fun `в фазе, гашение и минус с a больше нуля — не противофаза`() {
        // Обе мышцы от cos напрямую.
        assertTrue(!antiphase.check(snapshot(types, formulas, a, c, 0 to 1, 1 to 3, 1 to 4)))
        // Вторая мышца получает и cos, и минус: входы гасят друг друга.
        val both = snapshot(types, formulas, a, c, 0 to 1, 1 to 3, 1 to 2, 2 to 4, 1 to 4)
        assertEquals(OrganismSnapshot.PLUS or OrganismSnapshot.MINUS, both.polarityFrom(listOf(1)) { it == 2 }[4])
        assertTrue(!antiphase.check(both))
        // y = ax + b с a > 0 сигнал не переворачивает.
        assertTrue(!antiphase.check(snapshot(types, formulas, floatArrayOf(1f, 5f, 1f, 1f, 1f), c, 0 to 1, 1 to 3, 1 to 2, 2 to 4)))
        // cos без часов не качается.
        assertTrue(!antiphase.check(snapshot(types, formulas, a, c, 1 to 3, 1 to 2, 2 to 4)))
    }

    @Test
    fun `знак проходит цепочкой и круги не зацикливают обход`() {
        // cos -> мышца 3 -> мышца 4 -> минус 2 -> мышца 3 (круг): у мышцы 3 и плюс, и минус.
        val s = snapshot(types, formulas, a, c, 1 to 3, 3 to 4, 4 to 2, 2 to 3)
        val sign = s.polarityFrom(listOf(1)) { it == 2 }
        assertEquals(OrganismSnapshot.PLUS or OrganismSnapshot.MINUS, sign[3])
        assertEquals(OrganismSnapshot.PLUS or OrganismSnapshot.MINUS, sign[4])
    }

    // ------------------------------------------------------------ сходство с рыбкой

    private val fish = TutorialFish.likenessBody()

    /** Тело [body], повёрнутое на [deg] градусов, отражённое ([mirror]) и сдвинутое. */
    private fun moved(body: LikenessBody, deg: Double, mirror: Boolean, dx: Float, dy: Float): LikenessBody {
        val r = Math.toRadians(deg)
        val c = cos(r).toFloat()
        val s = sin(r).toFloat()
        val x = FloatArray(body.size)
        val y = FloatArray(body.size)
        for (i in 0 until body.size) {
            val px = if (mirror) -body.x[i] else body.x[i]
            x[i] = px * c - body.y[i] * s + dx
            y[i] = px * s + body.y[i] * c + dy
        }
        return LikenessBody(body.types, body.roles, x, y, body.linkFrom, body.linkTo)
    }

    @Test
    fun `сама рыбка — 100 процентов в любом повороте и отражении`() {
        assertEquals(100, TutorialLikeness.compare(fish, fish).total)
        val turned = TutorialLikeness.compare(fish, moved(fish, 90.0, mirror = true, dx = 7f, dy = -3f))
        assertEquals(100, turned.total, "поворот на 90° и отражение подбираются точно")
        val off = TutorialLikeness.compare(fish, moved(fish, 37.0, mirror = false, dx = 2f, dy = 2f))
        assertTrue(off.total >= 95, "поворот не кратный шагу перебора — почти 100, а не ${off.total}")
    }

    @Test
    fun `та же начинка в другой форме — около трети и больше, но заметно меньше копии`() {
        // Те же клетки и проводка, но вытянуты в одну линию.
        val line = LikenessBody(fish.types, fish.roles,
            FloatArray(fish.size) { it * TutorialFish.SPACING }, FloatArray(fish.size), fish.linkFrom, fish.linkTo)
        val result = TutorialLikeness.compare(fish, line)
        println("рыбка, вытянутая в линию: ${result.total}% (клетки ${result.cells}, связи ${result.links}, форма ${result.shape})")
        assertEquals(100, result.cells)
        assertEquals(100, result.links)
        assertTrue(result.total in 30..85, "другая форма с той же начинкой: ${result.total} (форма ${result.shape})")
    }

    @Test
    fun `совсем другой организм — мало`() {
        val zygote = LikenessBody(arrayOf("zygote"), arrayOf("zygote"), floatArrayOf(0f), floatArrayOf(0f), IntArray(0), IntArray(0))
        val result = TutorialLikeness.compare(fish, zygote)
        assertTrue(result.total < 25, "одна зигота против рыбки: ${result.total}")
        val empty = LikenessBody(emptyArray(), emptyArray(), FloatArray(0), FloatArray(0), IntArray(0), IntArray(0))
        assertEquals(0, TutorialLikeness.compare(fish, empty).total)
    }

    @Test
    fun `роли нейронов — по формуле`() {
        assertEquals("neuron:clock", TutorialLikeness.role("neuron", "time"))
        assertEquals(TutorialLikeness.role("neuron", "sin"), TutorialLikeness.role("neuron", "cos"), "sin рыбки и cos игрока — одно качание")
        assertEquals("neuron", TutorialLikeness.role("neuron", null))
        assertEquals("muscle", TutorialLikeness.role("muscle", "linear"))
        assertEquals(28, fish.size)
        assertEquals(10, fish.links, "часы -> 2 синуса, синусы -> 4 мышцы и нос, контроллер -> 3 хвоста")
    }
}
