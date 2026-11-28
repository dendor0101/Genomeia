package io.github.some_example_name.lwjgl3

import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Window

/**
 * Подмена плотности экрана на ПК: -Dgenomeia.density=2.8 — интерфейс верстается так, как на
 * телефоне с такой плотностью (шрифты, dp-отступы, размеры кнопок). Нужно для проверки вёрстки
 * при разных масштабах без телефона под рукой; вместе с -Dgenomeia.width/height даёт «телефон
 * в окне».
 *
 * Плотность в игре читают через Gdx.graphics.density больше чем в шестидесяти местах, поэтому
 * подменяется сам Gdx.graphics: окно каждый кадр ставит Gdx.graphics = свой graphics
 * (Lwjgl3Window.makeCurrent), значит, менять нужно поле окна. Поле приватное — отражением.
 * Вызывается из windowListener.created: это синхронно внутри Lwjgl3Window.create, контекст GL
 * уже текущий, а MyGame.create (шрифты!) ещё не вызван.
 *
 * Без свойства ничего не делает. Только десктоп и только отладка.
 */
object DensityOverride {
    @JvmStatic
    fun install(window: Lwjgl3Window) {
        val density = System.getProperty("genomeia.density")?.toFloatOrNull() ?: return
        val field = Lwjgl3Window::class.java.getDeclaredField("graphics").apply { isAccessible = true }
        val original = field.get(window) as Lwjgl3Graphics
        // Второй Lwjgl3Graphics перехватывает колбэк смены размера кадрового буфера — так и надо,
        // старый больше никто не спрашивает.
        field.set(window, object : Lwjgl3Graphics(window) {
            override fun getDensity() = density
        })
        System.out.println("DensityOverride: density ${original.density} -> $density")
    }
}
