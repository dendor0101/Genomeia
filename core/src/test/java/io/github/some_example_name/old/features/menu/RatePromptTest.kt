package io.github.some_example_name.old.features.menu

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Правила плашки «Оцените на itch.io» (RatePrompt): 40 минут без отчётов, показ только после
 * нового запуска, отчёт обнуляет счётчик, нажатие прячет навсегда.
 */
class RatePromptTest {

    private class MemoryStore : RatePromptStore {
        override var playSeconds = 0f
        override var rated = false
        var flushes = 0
        override fun flush() { flushes++ }
    }

    private val period = 30f

    /** Один «запуск»: загрузить, наиграть [seconds] секундами кадров по 1/60, сохранить на выходе. */
    private fun launch(store: MemoryStore, seconds: Float = 0f): RatePromptState {
        val state = RatePromptState()
        state.load(store)
        var left = seconds
        while (left > 0f) {
            val step = minOf(left, 1f / 60f)
            if (state.addPlayTime(step, period)) state.save(store)
            left -= step
        }
        state.save(store)
        return state
    }

    @Test
    fun newPlayerDoesNotSeeBanner() {
        assertFalse(launch(MemoryStore()).visible)
    }

    @Test
    fun bannerAppearsOnlyOnNextLaunchAfterFortyMinutes() {
        val store = MemoryStore()
        val first = launch(store, 41 * 60f)
        // Порог пройден посреди запуска — плашки ещё нет.
        assertFalse(first.visible)
        assertTrue(store.playSeconds >= RatePrompt.MIN_PLAY_SECONDS)
        assertTrue(launch(store).visible)
    }

    @Test
    fun playTimeAddsUpAcrossLaunches() {
        val store = MemoryStore()
        launch(store, 25 * 60f)
        assertFalse(launch(store, 16 * 60f).visible)
        assertTrue(launch(store).visible)
    }

    @Test
    fun justBelowThresholdIsNotEnough() {
        val store = MemoryStore()
        launch(store, 39 * 60f)
        assertFalse(launch(store).visible)
    }

    @Test
    fun reportResetsCounterAndHidesBanner() {
        val store = MemoryStore()
        launch(store, 45 * 60f)
        val state = launch(store)
        assertTrue(state.visible)
        state.reportSent()
        state.save(store)
        assertFalse(state.visible)
        assertEquals(0f, store.playSeconds)
        assertFalse(launch(store).visible)
    }

    @Test
    fun reportMidSessionRestartsTheFortyMinutes() {
        val store = MemoryStore()
        val state = RatePromptState()
        state.load(store)
        repeat(30 * 60) { state.addPlayTime(1f, period) }
        state.reportSent()
        repeat(30 * 60) { state.addPlayTime(1f, period) }
        state.save(store)
        // 60 минут всего, но после отчёта только 30.
        assertFalse(launch(store).visible)
        launch(store, 11 * 60f)
        assertTrue(launch(store).visible)
    }

    @Test
    fun ratedPlayerNeverSeesBannerAgain() {
        val store = MemoryStore()
        launch(store, 50 * 60f)
        val state = launch(store)
        assertTrue(state.visible)
        state.rated()
        state.save(store)
        assertFalse(state.visible)
        assertFalse(launch(store, 100 * 60f).visible)
        assertFalse(launch(store).visible)
    }

    @Test
    fun playTimeIsSavedPeriodicallyNotEveryFrame() {
        val store = MemoryStore()
        val state = RatePromptState()
        state.load(store)
        // Шаг 1/64 точен во float: ровно 30 с набегают на кадре 1920, без ошибки округления.
        repeat(64 * 60) { if (state.addPlayTime(1f / 64f, period)) state.save(store) }
        // Минута игры — два сохранения, а не 3840.
        assertEquals(2, store.flushes)
    }
}
