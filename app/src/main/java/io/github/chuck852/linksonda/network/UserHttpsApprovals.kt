package io.github.chuck852.linksonda.network

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.catalog.webHost
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class UserHttpsApprovalTarget(val targetKey: String, val url: String, val method: HttpMethod)

/** Accepts only an exact canonical HTTPS key that can be round-tripped to its request URL. */
internal fun approvalTargetFromKey(key: String): UserHttpsApprovalTarget? = runCatching {
    val parts = key.split(':', limit = 3)
    if (parts.size != 3 || parts[0] != ProbeProtocol.HTTPS.name) return null
    val method = HttpMethod.entries.firstOrNull { it.name == parts[1] } ?: return null
    val url = parts[2]
    val uri = URI(url)
    // The request model rejects user info, invalid ports, fragments and credential query keys.
    ProbeRequest.Http(uri, method, HttpExpectation(200..299))
    if (ProbeTargetKey.http(uri, method) != key) return null
    val wireUrl = url.toHttpUrlOrNull() ?: return null
    // The client can otherwise resolve dot segments or rewrite an unencoded path/query.
    if (uri.rawPath != wireUrl.encodedPath || uri.rawQuery != wireUrl.encodedQuery) return null
    UserHttpsApprovalTarget(key, url, method)
}.getOrNull()

/** Application-scoped local approvals. Admission limits and history use their existing stores. */
internal class UserHttpsApprovals(context: Context) {
    private val resolver = CatalogProbeEndpointResolver()
    private val lock = Mutex()
    private val preferences = loadPreferences(context)
    private val initial = readKeys()
    private var writable = initial != null
    private val state = MutableStateFlow(initial.orEmpty())
    val approvedKeys: StateFlow<Set<String>> = state.asStateFlow()

    fun candidate(config: ProbeConfig): UserHttpsApprovalTarget? {
        val request = config.request as? ProbeRequest.Http ?: return null
        if (!request.url.scheme.equals("https", ignoreCase = true)) return null
        val endpoint = runCatching { resolver.resolve(config) }.getOrNull() ?: return null
        val target = approvalTargetFromKey(endpoint.targetKey) ?: return null
        return target.takeIf { endpoint.identity.isUserIdentity(it) }
    }

    fun allows(target: ProbeExecutionTarget): Boolean {
        if (target.protocol != ProbeProtocol.HTTPS || target.targetKey !in approvedKeys.value) return false
        val candidate = approvalTargetFromKey(target.targetKey) ?: return false
        return target.identity.isUserIdentity(candidate)
    }

    suspend fun update(targetKey: String, approved: Boolean): Boolean = withContext(Dispatchers.IO) {
        val target = approvalTargetFromKey(targetKey) ?: return@withContext false
        if (approved && !isEligibleUserTarget(target)) return@withContext false
        lock.withLock {
            if (!writable) return@withLock false
            val current = state.value
            val updated = if (approved) current + targetKey else current - targetKey
            if (updated == current) return@withLock true
            if (!commit(updated)) {
                // SharedPreferences may change its process-local map even if the disk write fails.
                // Stop accepting approvals in this process until the persisted state can be read again.
                writable = false
                state.value = emptySet()
                return@withLock false
            }
            state.value = updated
            true
        }
    }

    private fun readKeys(): Set<String>? =
        runCatching {
            preferences?.getStringSet(APPROVED_KEYS, emptySet())
                ?.toSet()
                ?.takeIf { keys -> keys.all { approvalTargetFromKey(it) != null } }
        }.getOrNull()

    @SuppressLint("ApplySharedPref", "UseKtx") // Publish only after the synchronous edit reports success.
    private fun commit(approved: Set<String>): Boolean =
        runCatching { preferences?.edit()?.putStringSet(APPROVED_KEYS, approved)?.commit() == true }
            .getOrDefault(false)

    private companion object {
        const val PREFERENCES = "user-https-approvals"
        const val APPROVED_KEYS = "approved-keys"

        fun loadPreferences(context: Context): SharedPreferences? = runCatching {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        }.getOrNull()

        fun isEligibleUserTarget(target: UserHttpsApprovalTarget): Boolean = runCatching {
            val host = webHost(URI(target.url))
            val attempt = ProbeAttempt(
                targetKey = target.targetKey,
                protocol = ProbeProtocol.HTTPS,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = host,
                infrastructureKey = host,
            )
            BuiltInCatalogExecutionSource.policyFor(attempt)?.isUserIdentity(target) == true
        }.getOrDefault(false)

        fun ProbeEndpointIdentity.isUserIdentity(target: UserHttpsApprovalTarget): Boolean = runCatching {
            val host = webHost(URI(target.url))
            host !in BuiltInCatalogExecutionSource.hostPolicies &&
                endpointKey == host && infrastructureKey == host &&
                admissionGroup == "user:$host" &&
                approval == ProbeEndpointApproval.MANUAL_ONLY &&
                allowedProtocols == setOf(ProbeProtocol.HTTPS) &&
                allowedTargets == setOf(target.targetKey)
        }.getOrDefault(false)
    }
}
