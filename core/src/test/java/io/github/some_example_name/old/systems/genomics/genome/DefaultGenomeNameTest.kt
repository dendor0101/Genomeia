package io.github.some_example_name.old.systems.genomics.genome

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Имя по умолчанию и свободное на его основе («User genome (2)», SaveGenomeDialog) обучение считает «не придуманным»
 * и просит игрока назвать геном самому (TutorialGuide.save). Своё имя игрока — нет, даже похожее.
 */
class DefaultGenomeNameTest {

    @Test
    fun `имя по умолчанию и его свободные варианты`() {
        assertTrue(isDefaultGenomeName("User genome"))
        assertTrue(isDefaultGenomeName("User genome (2)"))
        assertTrue(isDefaultGenomeName("User genome (15)"))
    }

    @Test
    fun `своё имя игрока — не по умолчанию`() {
        assertFalse(isDefaultGenomeName("Rex"))
        assertFalse(isDefaultGenomeName("User genome 2"))
        assertFalse(isDefaultGenomeName("User genome (two)"))
        assertFalse(isDefaultGenomeName("My User genome (2)"))
        assertFalse(isDefaultGenomeName(""))
    }
}
