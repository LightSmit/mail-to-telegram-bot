package io.github.lightsmit.api

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MobileFilePolicyTest {
    @Test fun boundedBinarySize() {
        assertFalse(mobileFileSizeAllowed(0))
        assertFalse(mobileFileSizeAllowed(-1))
        assertTrue(mobileFileSizeAllowed(1))
        assertTrue(mobileFileSizeAllowed(MOBILE_MAX_FILE_BYTES.toLong()))
        assertFalse(mobileFileSizeAllowed(MOBILE_MAX_FILE_BYTES.toLong() + 1))
        assertFalse(mobileFileSizeAllowed(Long.MAX_VALUE))
    }
}
