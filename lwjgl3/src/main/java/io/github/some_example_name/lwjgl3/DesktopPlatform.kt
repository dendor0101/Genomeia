package io.github.some_example_name.lwjgl3

import io.github.some_example_name.old.core.HostServices
import io.github.some_example_name.threads.Threads
import java.io.File
import kotlin.system.exitProcess

/**
 * Всё, что игра на ПК берёт у JVM, но чего нет в браузере, а потому нет и в :core:
 * многопоточность (модуль :threads) и [HostServices] (где лежат классы, выход процесса).
 *
 * Звать первым делом в каждом main, который поднимает игру (лаунчер и проверки), — до
 * создания MyGame: контейнер симуляции берёт пул при первом обращении.
 */
object DesktopPlatform {
    @JvmStatic
    fun install() {
        Threads.install()
        HostServices.codeSourceOf = { type -> File(type.protectionDomain.codeSource.location.toURI()) }
        HostServices.exitProcess = { code -> exitProcess(code) }
    }
}
