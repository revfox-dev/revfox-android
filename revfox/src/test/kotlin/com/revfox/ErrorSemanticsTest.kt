package com.revfox

import com.revfox.internal.networking.HttpBackendClient
import com.revfox.internal.networking.TransferRejection
import com.revfox.internal.networking.httpStatus
import com.revfox.internal.networking.isPermanentRejection
import com.revfox.internal.networking.networkFailure
import com.revfox.internal.networking.transferRejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ErrorSemanticsTest {

    @Test fun unprocessableEntityIsPermanent() {
        assertTrue(httpError(422).isPermanentRejection)
    }

    @Test fun knownCodesArePermanent() {
        assertTrue(httpError(400, code = "receipt_invalid").isPermanentRejection)
        assertTrue(httpError(409, code = "store_mismatch").isPermanentRejection)
    }

    /** A half-configured backend answers 400 — retried, never finished. */
    @Test fun bareClientErrorIsNotPermanent() {
        assertFalse(httpError(400, "play store service account credentials are required").isPermanentRejection)
    }

    @Test fun serverErrorsAreNotPermanent() {
        assertFalse(httpError(500, code = "receipt_invalid").isPermanentRejection)
    }

    @Test fun networkFailuresAreNotPermanent() {
        val error = networkFailure(IOException("offline"))
        assertNull(error.httpStatus)
        assertFalse(error.isPermanentRejection)
    }

    @Test fun transferRejections() {
        assertEquals(TransferRejection.TRANSACTION_NOT_FOUND, httpError(400, "transaction not found").transferRejection)
        assertEquals(
            TransferRejection.ALREADY_OWNED,
            httpError(400, "Transaction already belongs to customer").transferRejection,
        )
        assertNull(httpError(400, "receipt is required").transferRejection)
        assertNull(httpError(500, "transaction not found").transferRejection)
        assertNull(networkFailure(IOException()).transferRejection)
    }

    @Test fun plainTextErrorKeepsStatusAndBody() {
        val error = HttpBackendClient.mapErrorResponse(400, "transaction not found\n")
        assertEquals("http_400", error.code)
        assertEquals("transaction not found", error.message)
        assertEquals(400, error.httpStatus)
    }

    @Test fun jsonErrorKeepsStatus() {
        val error = HttpBackendClient.mapErrorResponse(422, """{"code":"receipt_invalid","message":"bad"}""")
        assertEquals("receipt_invalid", error.code)
        assertEquals("bad", error.message)
        assertEquals(422, error.httpStatus)
    }

    @Test fun emptyBodyDescribesStatus() {
        assertEquals("HTTP 503", HttpBackendClient.mapErrorResponse(503, "").message)
    }
}
