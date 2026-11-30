package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.RestrictionReason
import java.net.ProtocolException
import okhttp3.Interceptor
import okhttp3.Response

internal fun Response.httpRestrictionReason(): RestrictionReason? = when {
    // Cloudflare's explicit challenge signal takes precedence over the status or body.
    header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true ->
        RestrictionReason.CHALLENGE
    code == 429 || code == 503 -> RestrictionReason.RATE_LIMITED
    code == 403 -> RestrictionReason.ACCESS_DENIED
    else -> null
}

/** Stops a challenge or a 503 before OkHttp can schedule a follow-up. */
internal fun Interceptor.Chain.proceedWithoutRestrictionFollowUp(): Response {
    val response = proceed(request())
    val reason = response.httpRestrictionReason()
    if (reason != null && (response.code == 503 || reason == RestrictionReason.CHALLENGE)) {
        val restriction = BlockedHttpResponseException(
            response.code,
            reason,
            response.header("Retry-After"),
        )
        response.close()
        throw restriction
    }
    return response
}

internal class BlockedHttpResponseException(
    val status: Int,
    val reason: RestrictionReason,
    val retryAfter: String?,
) : ProtocolException("HTTP $status restricted: $reason")

internal fun Throwable.findBlockedHttpResponse(): BlockedHttpResponseException? =
    generateSequence(this) { it.cause }.filterIsInstance<BlockedHttpResponseException>().firstOrNull()
