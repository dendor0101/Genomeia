package io.github.some_example_name.old.core

import java.io.File

/**
 * То, что умеет JVM на ПК, но чего нет в браузере (TeaVM): где лежат классы игры и как
 * завершить процесс. Сборка веба падала на одном упоминании Class.getProtectionDomain и
 * System.exit, поэтому в :core их нет, а ставит их лаунчер ПК (DesktopPlatform.install в
 * :lwjgl3). Образец — [PlatformTuning].
 *
 * Значения по умолчанию — как в вебе: «не знаем», и игра идёт по ветке без них.
 */
object HostServices {
    /**
     * Jar или каталог классов, из которого загружен [type] (CodeSource); null — неизвестно.
     * Нужно только на ПК: там данные игры лежат рядом с собранным jar (GameFiles).
     */
    var codeSourceOf: (type: Class<*>) -> File? = { null }

    /**
     * Завершить процесс с кодом выхода. null — нечем (веб): CrashHandler тогда закрывает игру
     * через Gdx.app.exit().
     */
    var exitProcess: ((code: Int) -> Unit)? = null

    /**
     * POST двоичного тела. null — обычный Gdx.net (ПК, телефон). Веб ставит своё: Gdx.net
     * браузера (gdx-teavm) читает поток тела как текст UTF-8 и портит двоичный .bug, а свой
     * заголовок вызвал бы предварительный запрос OPTIONS. [done] — код ответа (0 — сети нет),
     * текст ответа и ошибка; зовётся в потоке страницы.
     */
    var postBytes: ((url: String, contentType: String, body: ByteArray, timeoutMs: Int,
                     done: (status: Int, text: String?, error: String?) -> Unit) -> Unit)? = null
}
