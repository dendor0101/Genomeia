package io.github.some_example_name.physics

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * УСНУВШУЮ ЕДУ ОРГАНИЗМ СДВИГАЕТ, А НЕ УПИРАЕТСЯ В НЕЁ (отчёт игрока 05ff14a7525e, 08.12.2026: «еда зависла и стала
 * преградой до сильного удара по ней»).
 *
 * Спящая частица заморожена (обратная масса 0) и для остальных — неподвижная стена. Будило её только касание клетки,
 * сдвинувшейся за тик дальше WAKE_DRIFT_CELLS, а толкающий организм ею же и остановлен: сдвига нет — пробуждения нет.
 * Здесь решётка медленно (вдвое медленнее порога сдвига) едет на уснувшую частицу. Проверка проверяет своё: частица
 * действительно уснула до касания, решётка до неё доехала, и частица сдвинулась.
 */
class SleepingFoodPushTest {
    private val link = RustScenes.LINK

    @Test
    fun slowOrganismPushesSleepingFood() {
        val w = PhysicsWorld(PhysicsConfig(mapOf("ISLANDS" to "0")), scale = RustScenes.SCALE)
        w.state.quiet = true
        w.state.contactsOn = true
        w.sleepOn = true
        val h = link * kotlin.math.sqrt(3.0f) / 2f
        val foodX = 1f + 6f * link
        val foodY = 1f + h
        val food = w.freeParticle(w.addFree(foodX, foodY, 0.3f * link))

        // Сначала частица одна и засыпает; решётка — после, бодрствующей (команда скорости спящую не будит).
        var slept = false
        for (t in 0 until 200) {
            w.step()
            if (w.state.sleep.isAsleep(w.state.organismOf[food])) { slept = true; break }
        }
        assertTrue("частица так и не уснула — сцена не та", slept)
        val lattice = w.addBody(RustScenes.lattice(4, 3, x0 = 1f, y0 = 1f))
        val first = w.bodyFirst(lattice); val count = w.bodyCount(lattice)

        // Медленно: вдвое меньше порога пробуждения сдвигом за тик.
        val speed = 0.5f * WAKE_DRIFT_CELLS * w.state.linkScale / DT
        var reached = false
        for (t in 0 until 600) {
            for (k in 0 until count) w.setVelocity(first + k, speed, 0f)
            w.step()
            for (k in 0 until count) if (w.state.px[first + k] > foodX - 1.2f * link) reached = true
            if (w.state.px[food] > foodX + 0.5f * link) break
        }
        assertTrue("решётка не доехала до частицы", reached)
        assertTrue("уснувшая частица не сдвинулась: x ${w.state.px[food]} при начальном $foodX",
            w.state.px[food] > foodX + 0.5f * link)
    }
}
