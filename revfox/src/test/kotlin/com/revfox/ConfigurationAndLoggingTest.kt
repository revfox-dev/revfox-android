package com.revfox

import com.revfox.internal.log
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ConfigurationTest {

    private fun expect(code: String, configuration: RevFoxConfiguration) {
        try {
            configuration.validate()
            fail("expected $code")
        } catch (e: RevFoxError) {
            assertEquals(code, e.code)
        }
    }

    @Test fun validation() {
        configuration().validate()
        configuration().copy(baseUrl = "http://10.0.2.2:8080", allowInsecure = true).validate()
        expect("invalid_api_key", configuration().copy(apiKey = " "))
        expect("insecure_url", configuration().copy(baseUrl = "http://revfox.example.com"))
        expect("invalid_base_url", configuration().copy(baseUrl = "ftp://revfox.example.com"))
        expect("invalid_base_url", configuration().copy(baseUrl = "revfox.example.com"))
        expect("invalid_customer_id", configuration().copy(customerId = "  "))
    }
}

class LogLevelTest {
    private val messages = mutableListOf<Pair<RevFoxLogLevel, String>>()

    @After fun reset() {
        RevFox.logLevel = RevFoxLogLevel.INFO
        RevFox.logHandler = null
    }

    @Test fun defaultsToInfo() = assertEquals(RevFoxLogLevel.INFO, RevFox.logLevel)

    @Test fun dropsMessagesBelowTheLevelWithoutBuildingThem() {
        RevFox.logHandler = RevFoxLogHandler { level, message -> messages += level to message }
        log.debug { fail("built a dropped message"); "" }
        log.warn { "careful" }
        assertEquals(listOf(RevFoxLogLevel.WARN to "careful"), messages)
    }

    @Test fun longMessagesAreSplitForLogcat() {
        val message = "x".repeat(9_000)
        val parts = com.revfox.internal.SdkLogger.chunks(message)
        assertEquals(3, parts.size)
        assertEquals(true, parts[0].startsWith("(1/3) "))
        assertEquals(message, parts.joinToString("") { it.substringAfter(") ") })
        assertEquals(listOf("short"), com.revfox.internal.SdkLogger.chunks("short"))
    }

    @Test fun emitsDebugWhenEnabled() {
        RevFox.logLevel = RevFoxLogLevel.DEBUG
        RevFox.logHandler = RevFoxLogHandler { level, message -> messages += level to message }
        log.debug { "request" }
        assertEquals(listOf(RevFoxLogLevel.DEBUG to "request"), messages)
    }
}
