package io.github.some_example_name.render.microscope

import com.badlogic.gdx.utils.GdxRuntimeException
import java.io.IOException

/**
 * Ошибки, после которых микроскоп на этом устройстве просто не рисуется, а игра идёт дальше отладочным видом.
 *
 *  - [IllegalStateException] — буфер RGBA32F не собрался (Firefox на Windows, 08.12.2026: «Frame buffer couldn't be
 *    constructed: incomplete attachment»), шейдер не скомпилировался (check в программах микроскопа).
 *  - [GdxRuntimeException] — нет файла данных оптики. 09.12.2026, itch-8, веб (отчёт 4be3ce291748, браузер с
 *    маскировкой: «no OS», видеокарта «WebKit WebGL»): «File not found: microscope/runtime/noise.rgba» на стартовом
 *    экране — `noise.rgba.gz` в архиве есть, но браузер его не отдал игре (у всех остальных он грузится), и
 *    OpticalAssetData искал несжатый запасной вариант, которого в вебе нет. Фон меню строил микроскоп без перехвата —
 *    игра падала, не дойдя до меню.
 *  - [IOException] — файл оптики пришёл испорченным (OpticalAssetData: «не gzip и не разжатые данные»).
 *
 * Всё прочее — ошибка кода, её не глушить: пусть уходит отчётом.
 */
object MicroscopeUnavailable {
    fun matches(e: Throwable): Boolean {
        val message = e.message.orEmpty()
        return when (e) {
            is IllegalStateException -> message.startsWith("Frame buffer couldn't be constructed") ||
                message.startsWith("Microscope shader")
            is GdxRuntimeException -> "microscope/" in message.replace('\\', '/')
            is IOException -> true
            else -> false
        }
    }
}
