package com.revfox.internal.networking

import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxErrorCode
import com.revfox.RevFoxException
import com.revfox.internal.log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal interface BackendClient {
    suspend fun sendCustomerEvent(
        customerId: String,
        environment: RevFoxEnvironment,
        attributes: Map<String, String>?,
    ): CustomerResponse

    /**
     * @param productId The Play product id. Required for one-time products,
     *   whose purchase Google only looks up together with it.
     */
    suspend fun sendTransferEvent(customerId: String, purchaseToken: String, productId: String? = null): TransferResponse

    /**
     * @param productId The Play product id. Required for one-time products,
     *   whose purchase Google only looks up together with it.
     */
    suspend fun sendPurchaseEvent(
        customerId: String,
        purchaseToken: String,
        productId: String? = null,
        presentedPackageId: String? = null,
    ): PurchaseResponse

    suspend fun sendPackagesEvent(ids: List<String>): PackagesResponse
}

/**
 * Every call is a `POST {baseUrl}/sdk-events`; the `event_type` in the body
 * says which one it is. Failures surface as [RevFoxException] — with the HTTP
 * status in `httpStatus` when the backend answered at all.
 */
internal class HttpBackendClient(
    private val configuration: RevFoxConfiguration,
    private val client: OkHttpClient = OkHttpClient(),
) : BackendClient {

    override suspend fun sendCustomerEvent(
        customerId: String,
        environment: RevFoxEnvironment,
        attributes: Map<String, String>?,
    ): CustomerResponse = post(
        CustomerEventBody(
            customerId = customerId,
            environment = environment.name,
            attributes = attributes,
        ),
        CustomerEventBody.serializer(),
        CustomerResponse.serializer(),
    )

    override suspend fun sendTransferEvent(customerId: String, purchaseToken: String, productId: String?): TransferResponse = post(
        TransferEventBody(customerId = customerId, receipt = purchaseToken, productId = productId),
        TransferEventBody.serializer(),
        TransferResponse.serializer(),
    )

    override suspend fun sendPurchaseEvent(
        customerId: String,
        purchaseToken: String,
        productId: String?,
        presentedPackageId: String?,
    ): PurchaseResponse = post(
        PurchaseEventBody(
            customerId = customerId,
            receipt = purchaseToken,
            productId = productId,
            presentedPackageId = presentedPackageId,
        ),
        PurchaseEventBody.serializer(),
        PurchaseResponse.serializer(),
    )

    override suspend fun sendPackagesEvent(ids: List<String>): PackagesResponse = post(
        PackagesEventBody(packages = ids),
        PackagesEventBody.serializer(),
        PackagesResponse.serializer(),
    )

    private suspend fun <B, R> post(
        body: B,
        bodySerializer: KSerializer<B>,
        responseSerializer: KSerializer<R>,
    ): R {
        val url = configuration.baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("sdk-events")
            .build()
        val payload = json.encodeToString(bodySerializer, body)

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${configuration.apiKey}")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        log.debug { "request method=POST url=$url payload=$payload" }

        val (status, text) = try {
            execute(request)
        } catch (e: IOException) {
            throw networkFailure(e)
        }

        log.debug { "response status=$status url=$url body=$text" }

        if (status !in 200..299) throw mapErrorResponse(status, text)

        return try {
            json.decodeFromString(responseSerializer, text)
        } catch (e: Exception) {
            throw RevFoxException(
                code = RevFoxErrorCode.INVALID_RESPONSE,
                message = "The RevFox backend sent a response the SDK could not read.",
                cause = e,
                httpStatus = status,
            )
        }
    }

    private suspend fun execute(request: Request): Pair<Int, String> =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { it.code to it.body?.string().orEmpty() }
                    } catch (e: IOException) {
                        continuation.resumeWithException(e)
                        return
                    }
                    continuation.resume(result)
                }
            })
        }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            encodeDefaults = true
        }

        /**
         * The status has to survive onto every error, decoded body or not: the
         * purchase flow decides whether to complete a purchase based on whether
         * the backend rejected it (4xx) or merely failed to answer (5xx), and
         * it can only tell those apart from this field.
         */
        fun mapErrorResponse(status: Int, body: String): RevFoxException {
            val decoded = runCatching { json.decodeFromString(ErrorResponse.serializer(), body) }.getOrNull()
            if (decoded != null) {
                val known = RevFoxErrorCode.entries.firstOrNull { it.wireName == decoded.code }
                return RevFoxException(
                    code = known ?: RevFoxErrorCode.BACKEND_ERROR,
                    message = decoded.message,
                    httpStatus = status,
                    backendCode = decoded.code.takeIf { known == null },
                    backendDetails = decoded.userInfo,
                )
            }
            val text = body.trim()
            return RevFoxException(
                code = RevFoxErrorCode.HTTP_ERROR,
                message = text.ifEmpty { "HTTP $status" },
                httpStatus = status,
            )
        }
    }
}
