package io.github.some_example_name.render.microscope

import kotlin.test.*
import io.github.some_example_name.render.RenderMode

class MenuBackgroundBudgetTest {
    @Test fun debugDuringWarmupDoesNotDisableTheMicroscope() {
        var ready = false
        val budget = MenuBackgroundBudget(microscopeReady = { ready })
        assertEquals(RenderMode.DEBUG, budget.mode)
        budget.prepareFrame()
        repeat(180) { assertFalse(budget.shouldMeasure(1280, 720, true)) }
        assertFalse(budget.decided)
        budget.beginVisit()
        ready = true
        assertEquals(RenderMode.DEBUG, budget.mode)
        budget.prepareFrame()
        assertEquals(RenderMode.TISSUE_MAP, budget.mode)
        budget.giveUp()
        assertEquals(RenderMode.DEBUG, budget.mode)
    }

    @Test fun forcedDebugNeverStartsCompilation() {
        val budget = MenuBackgroundBudget(forceDebug = true, microscopeReady = { error("unexpected compilation") })
        budget.prepareFrame()
        assertEquals(RenderMode.DEBUG, budget.mode)
    }

    @Test fun failedMicroscopeStaysOffAfterResizeAndNextVisit() {
        val budget = MenuBackgroundBudget()
        budget.giveUp()
        budget.record(0.1)
        budget.beginVisit()
        repeat(100) { assertFalse(budget.shouldMeasure(1280, 720, true)) }
        assertTrue(budget.useDebug)
        assertTrue(budget.decided)
    }

    @Test fun onlyOpticsFailuresSwitchToDebug() {
        assertTrue(MicroscopeUnavailable.matches(com.badlogic.gdx.utils.GdxRuntimeException(
            "File not found: microscope/runtime/noise.rgba (Internal)")))
        assertTrue(MicroscopeUnavailable.matches(IllegalStateException(
            "Frame buffer couldn't be constructed: incomplete attachment")))
        assertTrue(MicroscopeUnavailable.matches(IllegalStateException("Microscope shader #version 300 es")))
        assertTrue(MicroscopeUnavailable.matches(java.io.IOException("noise.rgba.gz")))
        assertFalse(MicroscopeUnavailable.matches(IllegalStateException("unexpected state")))
        assertFalse(MicroscopeUnavailable.matches(com.badlogic.gdx.utils.GdxRuntimeException("File not found: fonts/x")))
    }

    @Test fun mobileStartsInDebugAndNeverSamples() {
        val budget = MenuBackgroundBudget(forceDebug = true)
        repeat(2) { visit ->
            budget.beginVisit()
            repeat(180) { assertFalse(budget.shouldMeasure(1080, 1920 - visit, true)) }
            assertEquals(io.github.some_example_name.render.RenderMode.DEBUG, budget.mode)
        }
    }

    @Test fun fastGpuIgnoresIsolatedStalls() {
        val budget = MenuBackgroundBudget()
        repeat(89) { assertFalse(budget.shouldMeasure(1920, 1080, true)) }
        assertTrue(budget.shouldMeasure(1920, 1080, true))
        doubleArrayOf(.4, .5, 100.0, .5, .6, 20.0, .4).forEach(budget::record)
        assertTrue(budget.decided)
        assertFalse(budget.useDebug)
        assertEquals(.5, budget.medianMillis)
        repeat(200) { assertFalse(budget.shouldMeasure(1920, 1080, true)) }
    }

    @Test fun slowGpuStaysOnDebugAcrossVisitsAndResize() {
        val budget = MenuBackgroundBudget()
        repeat(7) { budget.record(9.0) }
        assertTrue(budget.useDebug)
        budget.beginVisit()
        repeat(200) { assertFalse(budget.shouldMeasure(2560, 1440, true)) }
        assertTrue(budget.useDebug)
    }

    @Test fun changedResolutionRestartsWarmupAndSampling() {
        val budget = MenuBackgroundBudget()
        repeat(90) { budget.shouldMeasure(900, 900, true) }
        repeat(7) { budget.record(2.0) }
        assertTrue(budget.decided)
        assertFalse(budget.shouldMeasure(3440, 1440, true))
        assertFalse(budget.decided)
        repeat(88) { assertFalse(budget.shouldMeasure(3440, 1440, true)) }
        assertTrue(budget.shouldMeasure(3440, 1440, true))
        repeat(7) { budget.record(10.0) }
        assertTrue(budget.useDebug)
    }

    @Test fun unreadyFramesDoNotCountAndProbesAreSpaced() {
        val budget = MenuBackgroundBudget()
        repeat(1000) { assertFalse(budget.shouldMeasure(900, 900, false)) }
        var probes = 0
        repeat(162) { if (budget.shouldMeasure(900, 900, true)) probes++ }
        assertEquals(7, probes)
    }
}
