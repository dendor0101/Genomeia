package io.github.some_example_name.old.core

import com.badlogic.gdx.Preferences
import com.badlogic.gdx.utils.GdxRuntimeException
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Хранилище, в которое нельзя писать (браузер запретил, папка только для чтения), не роняет игру (крашы 08.12.2026). */
class PreferencesFlushTest {
    private fun prefs(failing: Boolean): Preferences =
        Proxy.newProxyInstance(Preferences::class.java.classLoader, arrayOf(Preferences::class.java)) { _, method, _ ->
            if (method.name == "flush" && failing) throw GdxRuntimeException("Couldn't flush preferences")
            null
        } as Preferences

    @Test
    fun failingFlushIsReportedNotThrown() = assertFalse(prefs(failing = true).flushSafely())

    @Test
    fun workingFlushIsReported() = assertTrue(prefs(failing = false).flushSafely())
}
