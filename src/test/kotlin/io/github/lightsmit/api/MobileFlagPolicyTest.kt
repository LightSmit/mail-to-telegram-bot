package io.github.lightsmit.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MobileFlagPolicyTest {
    @Test fun onlyExplicitSupportedFlags() {
        assertEquals(MobileFlag.SEEN, mobileFlag("seen"))
        assertEquals(MobileFlag.STARRED, mobileFlag("starred"))
        for (invalid in listOf("", "delete", "archive", "toggle", "Seen")) assertNull(mobileFlag(invalid))
    }

    @Test fun uidMustBeInCurrentValidityAndAllowedWindow() {
        assertTrue(mobileUidAllowed(100, 100, 7, listOf(7L, 8L)))
        assertFalse(mobileUidAllowed(100, 101, 7, listOf(7L)))
        assertFalse(mobileUidAllowed(100, 100, 9, listOf(7L, 8L)))
        assertFalse(mobileUidAllowed(0, 0, 7, listOf(7L)))
        assertFalse(mobileUidAllowed(100, 100, 0, listOf(0L)))
    }
}
