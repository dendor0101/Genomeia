package io.github.some_example_name.old.bug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplaySavesTest {
    @Test fun noKeyMeansNoPoints() {
        assertTrue(ReplaySaves.parse(null).isEmpty)
        assertTrue(ReplaySaves.parse(" ").isEmpty)
        assertTrue(ReplaySaves.parse(null).allSaved)
    }

    @Test fun pointsGoInReplayOrder() {
        val saves = ReplaySaves.parse("5:73000, 1:87700")
        val first = saves.next()!!
        assertEquals(1, first.epoch)
        assertEquals(87700, first.tick)
        assertEquals("replay-e1-t87700", first.slot)
    }

    /** После записи мир эпохи уже не игрока: вторая точка в той же эпохе писала бы мир, которого у игрока не было. */
    @Test fun twoPointsInOneEpochAreRefused() {
        assertFailsWith<IllegalArgumentException> { ReplaySaves.parse("1:100,1:200") }
    }

    @Test fun malformedPointIsRefused() {
        assertFailsWith<IllegalArgumentException> { ReplaySaves.parse("87700") }
        assertFailsWith<IllegalArgumentException> { ReplaySaves.parse("0:10") }
        assertFailsWith<IllegalArgumentException> { ReplaySaves.parse("1:-5") }
        assertFailsWith<IllegalArgumentException> { ReplaySaves.parse("1:x") }
    }

    /**
     * Мир держится на тике точки и после него, пока точка не записана; другую эпоху и тики раньше точка не держит.
     * После последней точки мир стоит до конца повтора: иначе поток мира ушёл бы вперёд до паузы (прогон 01.12 с
     * двумя точками дошёл до конца записи — повтор не останавливался).
     */
    @Test fun worldIsHeldFromThePointUntilItIsSaved() {
        val saves = ReplaySaves.parse("2:500")
        assertFalse(saves.mustHold(1, 900))
        assertFalse(saves.mustHold(2, 499))
        assertTrue(saves.mustHold(2, 500))
        val point = saves.next()!!
        point.state = ReplaySaves.SAVING
        assertTrue(saves.mustHold(2, 500))
        assertTrue(saves.onSaved(point.slot, 500))
        assertFalse(saves.onSaved("чужой слот", 500))
        point.state = ReplaySaves.DONE
        assertNull(saves.next())
        assertTrue(saves.allDone)
        assertTrue(saves.mustHold(2, 500))
    }

    /** Между точками разных эпох мир идёт: первая записана, вторая ещё впереди. */
    @Test fun worldRunsBetweenPoints() {
        val saves = ReplaySaves.parse("1:10,3:20")
        saves.next()!!.state = ReplaySaves.DONE
        assertFalse(saves.mustHold(1, 11))
        assertFalse(saves.mustHold(2, 5))
        assertTrue(saves.mustHold(3, 20))
    }

    /** Хэши эпохи после записи не сверяются, но только когда мир действительно снят. */
    @Test fun hashesAreSkippedOnlyInTheEpochThatWasSaved() {
        val saves = ReplaySaves.parse("1:10,3:20")
        val first = saves.next()!!
        assertFalse(saves.savedIn(1))
        first.state = ReplaySaves.DONE
        first.error = "не вышло"
        assertFalse(saves.savedIn(1))
        first.error = null
        assertTrue(saves.savedIn(1))
        assertFalse(saves.savedIn(3))
        assertFalse(saves.allSaved)
    }
}
