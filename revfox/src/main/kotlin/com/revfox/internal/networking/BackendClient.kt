package com.revfox.internal.networking

import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxError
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
    fun initialize(configuration: RevFoxConfiguration)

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
 * says which one it is. Failures surface as [RevFoxError] — with the HTTP
 * status in `userInfo` when the backend answered at all, see [httpStatus].
 */
internal class HttpBackendClient(
    private val client: OkHttpClient = OkHttpClient(),
) : BackendClient {

    @Volatile private var configuration: RevFoxConfiguration? = null

    override fun initialize(configuration: RevFoxConfiguration) {
        this.configuration = configuration
    }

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
        val configuration = configuration
            ?: throw RevFoxError("not_initialized", "BackendClient is not initialized")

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
            throw RevFoxError(
                code = "invalid_response",
                message = "The RevFox backend sent a response the SDK could not read.",
                userInfo = mapOf(
                    HTTP_STATUS_KEY to status.toString(),
                    "underlyingError" to e.toString(),
                ),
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
         * purchase flow decides whether to finish a purchase based on whether
         * the backend rejected it (4xx) or merely failed to answer (5xx), and
         * it can only tell those apart from this field.
         */
        fun mapErrorResponse(status: Int, body: String): RevFoxError {
            val decoded = runCatching { json.decodeFromString(ErrorResponse.serializer(), body) }.getOrNull()
            if (decoded != null) {
                return RevFoxError(
                    code = decoded.code,
                    message = decoded.message,
                    userInfo = decoded.userInfo + (HTTP_STATUS_KEY to status.toString()),
                )
            }
            val text = body.trim()
            return RevFoxError(
                code = "http_$status",
                message = text.ifEmpty { "HTTP $status" },
                userInfo = mapOf(HTTP_STATUS_KEY to status.toString()),
            )
        }
    }
}
