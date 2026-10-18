package com.revfox

import com.revfox.internal.attributes.osVersion
import com.revfox.internal.attributes.sdkVersion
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

class SdkVersionTest {

    @Test fun nativeAppReportsThisSdk() {
        assertEquals("0.1.0", sdkVersion(null, "0.1.0"))
    }

    @Test fun wrapperReportsItsNameAndVersion() {
        assertEquals("flutter 0.2.0", sdkVersion(RevFoxPlatformInfo("flutter", "0.2.0"), "0.1.0"))
    }
}
