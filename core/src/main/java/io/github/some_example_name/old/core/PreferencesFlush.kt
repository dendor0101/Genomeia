package io.github.some_example_name.old.core

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Preferences
import com.badlogic.gdx.utils.GdxRuntimeException

/**
 * ЗАПИСЬ НАСТРОЕК НЕ РОНЯЕТ ИГРУ. Хранилище бывает недоступно: браузер запрещает сайту запись (встроенный фрейм,
 * блокировка сторонних данных, переполненное хранилище), папка только для чтения. libGDX тогда бросает «Couldn't flush
 * preferences», и веб-версия падала ещё на старте (крашы 08.12.2026, `deviceId=nodevice` — номер устройства тоже не
 * записался). Настройка, которая не сохранилась, хуже краша только тем, что в следующий раз её не будет.
 *
 * @return true — записано.
 */
fun Preferences.flushSafely(): Boolean = try {
    flush()
    true
} catch (e: GdxRuntimeException) {
    Gdx.app?.log("Preferences", "настройки не записаны: ${e.cause?.message ?: e.message}")
    false
}
