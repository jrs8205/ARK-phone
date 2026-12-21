package org.jarsi.arkphone.util

import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSearchTest {
    @Test
    fun suggestionWhitespaceDoesNotHideNames() {
        assertTrue(PhoneSearch(" Alice ").matches("Alice", null))
        assertTrue(PhoneSearch(" ").matches(null, null))
    }
}
