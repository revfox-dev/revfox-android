package com.revfox

import com.revfox.internal.networking.HttpBackendClient
import com.revfox.internal.networking.TransferRejection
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
        assertTrue(httpError(400, code = RevFoxErrorCode.RECEIPT_INVALID).isPermanentRejection)
        assertTrue(httpError(409, code = RevFoxErrorCode.STORE_MISMATCH).isPermanentRejection)
    }

    /** A half-configured backend answers 400 — retried, never completed. */
    @Test fun bareClientErrorIsNotPermanent() {
        assertFalse(httpError(400, "play store service account credentials are required").isPermanentRejection)
    }

    @Test fun serverErrorsAreNotPermanent() {
        assertFalse(httpError(500, code = RevFoxErrorCode.RECEIPT_INVALID).isPermanentRejection)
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
        assertEquals(RevFoxErrorCode.HTTP_ERROR, error.code)
        assertEquals("transaction not found", error.message)
        assertEquals(400, error.httpStatus)
    }

    @Test fun jsonErrorKeepsStatus() {
        val error = HttpBackendClient.mapErrorResponse(422, """{"code":"receipt_invalid","message":"bad"}""")
        assertEquals(RevFoxErrorCode.RECEIPT_INVALID, error.code)
        assertEquals("bad", error.message)
        assertEquals(422, error.httpStatus)
    }

    @Test fun emptyBodyDescribesStatus() {
        assertEquals("HTTP 503", HttpBackendClient.mapErrorResponse(503, "").message)
    }

    @Test fun unknownBackendCodeKeepsRawCodeAndDetails() {
        val e = HttpBackendClient.mapErrorResponse(400, """{"code":"quota_exceeded","message":"m","userInfo":{"limit":"5"}}""")
        assertEquals(RevFoxErrorCode.BACKEND_ERROR, e.code)
        assertEquals("quota_exceeded", e.backendCode)
        assertEquals(mapOf("limit" to "5"), e.backendDetails)
        assertEquals(400, e.httpStatus)
        assertFalse(e.isPermanentRejection)
    }

    @Test fun knownBackendCodeMapsToItsValue() {
        val e = HttpBackendClient.mapErrorResponse(400, """{"code":"receipt_invalid","message":"m"}""")
        assertEquals(RevFoxErrorCode.RECEIPT_INVALID, e.code)
        assertTrue(e.isPermanentRejection)
    }

    @Test fun wireNamesMatchTheOldCodes() {
        assertEquals("not_initialized", RevFoxErrorCode.NOT_INITIALIZED.wireName)
        assertEquals("product_already_purchased", RevFoxErrorCode.PRODUCT_ALREADY_PURCHASED.wireName)
    }
}
