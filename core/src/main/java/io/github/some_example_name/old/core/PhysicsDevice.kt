package io.github.some_example_name.old.core

import io.github.some_example_name.physics.TickDevice

/**
 * ФИЗИКА МИРА НА ВИДЕОКАРТЕ (опыт с CUDA, этап 5; CUDA_PORT.md в ветке cuda-physics).
 *
 * Устройство тика решателя ставит лаунчер ПК, если есть карта NVIDIA с драйвером ([factory]); на Android, iOS и без такой
 * карты — null, и физика всегда на процессоре. Включает игрок в настройках ([settingOn], GlobalSettings.GPU_PHYSICS).
 *
 * Биты мира от выключателя не зависят: устройство считает тик ровно как Kotlin или отдаёт его Kotlin
 * (PhysicsWorld.tickDevice, physics/solver/DeviceTick.kt). Поэтому выключатель — не команда мира и в журнал мира не идёт:
 * .bug, записанный с физикой на карте, повторяется на процессоре, и наоборот. Разработчик может повторить .bug на карте
 * мимо настроек: -Dgenomeia.gpuPhysics=1 (или =0 — только процессор).
 */
object PhysicsDevice {
    /** Создать устройство тика (лаунчер ПК); null — карты нет. */
    @Volatile var factory: (() -> TickDevice)? = null

    /** Выключатель игрока (настройки). Пишут UserPreferences и экран настроек. */
    @Volatile var settingOn = false

    private val forced: Boolean? = System.getProperty("genomeia.gpuPhysics")?.let { it == "1" }

    /** Есть ли чем считать физику на карте. */
    val isSupported: Boolean get() = factory != null

    /** Считать ли физику мира на карте сейчас. */
    val wanted: Boolean get() = factory != null && (forced ?: settingOn)

    /** Последнее созданное устройство: его счётчики — для отладочного текста и проверок. */
    @Volatile var last: TickDevice? = null
}
