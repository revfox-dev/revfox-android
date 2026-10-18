package com.revfox

import com.revfox.internal.attributes.osVersion
import org.junit.Assert.assertEquals
import org.junit.Test

class OsVersionTest {

    @Test fun addsTheApiLevel() {
        assertEquals("14 (API 34)", osVersion("14", 34))
        assertEquals("15 (API 35)", osVersion("15", 35))
    }

    @Test fun keepsWhatIsKnown() {
        assertEquals("14", osVersion("14", 0))
        assertEquals("API 34", osVersion("", 34))
        assertEquals("", osVersion("", 0))
    }
}
