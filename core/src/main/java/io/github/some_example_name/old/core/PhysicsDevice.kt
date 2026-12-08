package io.github.some_example_name.old.core

import io.github.some_example_name.physics.TickDevice

/**
 * ФИЗИКА МИРА НА ВИДЕОКАРТЕ (опыт с CUDA, этап 5; docs/CUDA_PORT.md в ветке cuda-physics).
 *
 * Устройство тика решателя ставит лаунчер ПК, если есть карта NVIDIA с драйвером ([factory]); на Android, iOS и без такой
 * карты — null, и физика всегда на процессоре. Включает игрок в настройках ([settingOn], GlobalSettings.GPU_PHYSICS) — когда
 * карту ему предлагают ([OFFERED_TO_PLAYERS]; с 02.12.2026 — нет).
 *
 * Биты мира от выключателя ЗАВИСЯТ (30.11): с вариантом Б событий посреди тика (решение автора 29.11, docs/CUDA_PORT.md в ветке
 * cuda-physics) тик с разрывом или гибелью карта считает своим законом, и мир на карте расходится с миром на процессоре на
 * первом таком тике. Поэтому чем считалась физика, пишет журнал мира (PhysicsDeviceUsed — в начале тика при смене, решает
 * SimulationSystem.latchPhysicsDevice), а повтор .bug считает на том же: на карте, если она есть, иначе предупреждает, что
 * разойдётся. Какая карта и драйвер — в манифесте отчёта ([description]). Разработчик может повторить .bug мимо записи:
 * -Dgenomeia.gpuPhysics=1 (или =0 — только процессор).
 */
object PhysicsDevice {
    /** Создать устройство тика (лаунчер ПК); null — карты нет. */
    @Volatile var factory: (() -> TickDevice)? = null

    /** Выключатель игрока (настройки). Пишут UserPreferences и экран настроек. */
    @Volatile var settingOn = false

    /**
     * ПРЕДЛАГАТЬ ЛИ ИГРОКУ ФИЗИКУ НА КАРТЕ (релиз 02.12.2026, решение автора «скрыть»). В alpha `c8073fc7` законы Kotlin и
     * Rust ушли вперёд карты: список пар касаний каждый подшаг и после отката CCD (одни биты островов и «всего мира»),
     * отдача кости в пределе длины и проекция по массам (тяга у стенки) — docs/TODO.md, раздел 2, и «Отдача кости … на карте
     * CUDA». Карта считает прежним законом: тяга у стенки там осталась, а повтор записи с картой не сходится
     * (`bugReplayCheck -PrecordGpu=1` — тик 60). Пока карта не догонит, галочки в настройках нет, а сохранённое «включено»
     * прошлых сборок не действует. Повтор записи, сделанной на карте, и ключ разработчика -Dgenomeia.gpuPhysics работают
     * как прежде. Вернуть — true, когда ветка CUDA повторит оба закона.
     */
    const val OFFERED_TO_PLAYERS = false

    private val forced: Boolean? = System.getProperty("genomeia.gpuPhysics")?.let { it == "1" }

    /** Ключ разработчика -Dgenomeia.gpuPhysics: true/false — мимо настроек и записи .bug; null — ключа нет. */
    val forcedChoice: Boolean? get() = forced

    /** Есть ли чем считать физику на карте. */
    val isSupported: Boolean get() = factory != null

    /**
     * Чем считается физика мира — для манифеста отчёта о баге: последнее устройство тика (карта, драйвер, закон событий) или
     * «процессор», если устройства не заводилось.
     */
    fun description(): String = last?.description?.takeIf { it.isNotEmpty() } ?: "процессор"

    /** Считать ли физику мира на карте сейчас: выключатель игрока — только если карту ему предлагают ([OFFERED_TO_PLAYERS]). */
    val wanted: Boolean get() = factory != null && (forced ?: (OFFERED_TO_PLAYERS && settingOn))

    /** Последнее созданное устройство: его счётчики — для отладочного текста и проверок. */
    @Volatile var last: TickDevice? = null
}
