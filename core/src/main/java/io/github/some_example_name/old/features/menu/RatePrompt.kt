package io.github.some_example_name.old.features.menu

import io.github.some_example_name.old.core.flushSafely
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Preferences
import io.github.some_example_name.old.bug.BugReplay

/**
 * Когда показывать плашку «Оцените на itch.io» (решение автора 02.12): просить оценку только
 * у тех, кому игра, скорее всего, нравится, — тогда на itch.io приходят хорошие оценки.
 *
 * Правила:
 * - игрок наиграл не меньше [MIN_PLAY_SECONDS] (40 минут) с последнего отправленного отчёта;
 * - решение принимается один раз на запуске ([onLaunch]): плашка появляется в меню только
 *   после нового входа в игру, а не посреди сессии, в которой набежали 40 минут;
 * - любой отчёт обнуляет счётчик и сразу прячет плашку (BugReportDialog.markHandled: отправлен
 *   вручную или автоматически, сохранён, «поделиться», а у краша — и просто закрытое окно
 *   краша: краш сам по себе плохой опыт). Недовольному игроку оценку не предлагаем, а
 *   следующие 40 минут без отчётов снова дают право на плашку;
 * - нажал плашку — больше не показываем: игрок уже на странице оценки, напоминать незачем.
 *
 * Время — секунды, пока игра на экране (кадры идут), вместе с меню. Свёрнутая игра кадров не
 * получает; шаг кадра ограничен [MAX_FRAME_SECONDS], чтобы сон ноутбука не засчитался игрой.
 *
 * Это не логика мира: время здесь влияет только на вид меню. При повторе бага ([BugReplay])
 * не читаем и не пишем — как [io.github.some_example_name.old.features.settings.UserPreferences]:
 * плашки нет, а счётчик разработчика повтор не трогает.
 */
object RatePrompt {

    const val MIN_PLAY_SECONDS = 40f * 60f

    /** Шаг кадра больше этого — пауза (сон, отладчик), а не игра. */
    private const val MAX_FRAME_SECONDS = 1f

    /** Как часто сбрасывать счётчик на диск: падение теряет не больше этого. */
    private const val SAVE_PERIOD_SECONDS = 30f

    /** Отдельный файл, как genomeia-optical: настройки игрока не смешиваем со счётчиком. */
    private val store: RatePromptStore by lazy { GdxRatePromptStore(Gdx.app.getPreferences("genomeia-rate")) }

    private val state = RatePromptState()

    /** Показывать ли плашку сейчас. Меню сверяет его каждый кадр — проверка одного поля. */
    val isVisible: Boolean get() = state.visible

    /** Один раз на запуск, до первого экрана. */
    fun onLaunch() {
        if (BugReplay.isActive) return
        state.load(store)
    }

    /** Каждый кадр игры. */
    fun onFrame(deltaSeconds: Float) {
        if (BugReplay.isActive) return
        if (state.addPlayTime(deltaSeconds.coerceIn(0f, MAX_FRAME_SECONDS), SAVE_PERIOD_SECONDS)) state.save(store)
    }

    /** Игрок отправил, сохранил или передал отчёт. */
    fun onReport() {
        if (BugReplay.isActive) return
        state.reportSent()
        state.save(store)
    }

    /** Игрок нажал плашку. */
    fun onRated() {
        if (BugReplay.isActive) return
        state.rated()
        state.save(store)
    }

    /** Игру сворачивают или закрывают: досохранить набежавшие секунды. */
    fun flush() {
        if (BugReplay.isActive) return
        state.save(store)
    }
}

/** Где лежит счётчик; в тестах — в памяти, в игре — libGDX Preferences. */
internal interface RatePromptStore {
    var playSeconds: Float
    var rated: Boolean
    fun flush()
}

private class GdxRatePromptStore(private val prefs: Preferences) : RatePromptStore {
    override var playSeconds: Float
        get() = prefs.getFloat(PLAY_SECONDS, 0f)
        set(value) { prefs.putFloat(PLAY_SECONDS, value) }
    override var rated: Boolean
        get() = prefs.getBoolean(RATED, false)
        set(value) { prefs.putBoolean(RATED, value) }

    override fun flush() { prefs.flushSafely() }

    private companion object {
        const val PLAY_SECONDS = "play_seconds_since_report"
        const val RATED = "rated"
    }
}

/** Правила [RatePrompt] без Gdx — их проверяет RatePromptTest. */
internal class RatePromptState {
    /** Секунды игры с последнего отчёта, включая текущий запуск. */
    var playSeconds = 0f
        private set
    var rated = false
        private set
    /** Решено на запуске; отчёт или нажатие в этом запуске снимают. */
    var visible = false
        private set
    private var unsavedSeconds = 0f

    fun load(store: RatePromptStore) {
        playSeconds = store.playSeconds.coerceAtLeast(0f)
        rated = store.rated
        visible = !rated && playSeconds >= RatePrompt.MIN_PLAY_SECONDS
        unsavedSeconds = 0f
    }

    /** true — пора сохранить. Плашку не показывает: это делает только следующий [load]. */
    fun addPlayTime(seconds: Float, savePeriod: Float): Boolean {
        playSeconds += seconds
        unsavedSeconds += seconds
        return unsavedSeconds >= savePeriod
    }

    fun reportSent() {
        playSeconds = 0f
        visible = false
    }

    fun rated() {
        rated = true
        visible = false
    }

    fun save(store: RatePromptStore) {
        store.playSeconds = playSeconds
        store.rated = rated
        store.flush()
        unsavedSeconds = 0f
    }
}
