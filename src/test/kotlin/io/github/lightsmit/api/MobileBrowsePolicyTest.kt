package io.github.lightsmit.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MobileBrowsePolicyTest {
    @Test
    fun freeWindowIsBounded() {
        assertEquals(20, mobileBrowseLimit(false, 20, 0, 50))
        assertEquals(1, mobileBrowseLimit(false, 20, 19, 50))
        assertNull(mobileBrowseLimit(false, 20, 20, 1))
        assertEquals(50, mobileBrowseLimit(true, 20, 20, 50))
        assertNull(mobileBrowseLimit(true, 20, -1, 20))
        assertNull(mobileBrowseLimit(true, 20, 0, 51))
    }
}
