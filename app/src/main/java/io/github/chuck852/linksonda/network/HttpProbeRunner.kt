package io.github.chuck852.linksonda.network

import android.security.NetworkSecurityPolicy
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.DiagnosticGap
import io.github.chuck852.linksonda.domain.DiagnosticRecorder
import io.github.chuck852.linksonda.domain.DiagnosticSource
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.HttpReplyFact
import io.github.chuck852.linksonda.domain.RedirectFact
import io.github.chuck852.linksonda.domain.StageOutcome
import io.github.chuck852.linksonda.domain.TlsFact
import io.github.chuck852.linksonda.domain.TransferLayer
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.HttpObservation
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeObservations
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.ProbeRunner
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.time.Clock
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

/**
 * HTTP and HTTPS checks with manual redirects.
 *
 * Each HTTP hop is authorized as one request attempt. DNS lookups and selected TCP routes are
 * separately authorized. A direct IP literal's first connection is covered by its hop grant.
 * Reused connections naturally produce no DNS/TCP/TLS phases.
 */
internal class HttpProbeRunner internal constructor(
    private val baseClient: OkHttpClient,
    private val clock: Clock,
    hostResolver: HostResolver = SystemHostResolver(),
    private val cleartextPermitted: (String) -> Boolean = { host ->
        NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
    },
    private val localAccess: ProbeLocalNetworkAccess = ProbeLocalNetworkAccess(),
) : ProbeRunner {
    private val resolver = BoundedHostResolver(hostResolver)
    private val beforeConnect = ThreadLocal<() -> Unit>()
    private val poolLock = Any()
    private var pooledNetwork: Pair<String, String?>? = null
    private var networkPool = baseClient.connectionPool
    private val transportSockets = TransportSocketFactory(baseClient.socketFactory, beforeConnect)
    private val proxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy>? =
            baseClient.proxySelector.select(uri)?.also { proxies ->
                // OkHttp constructs SOCKS sockets outside the configured SocketFactory.
                if (proxies.any { it.type() == Proxy.Type.SOCKS }) throw UnsupportedProxyException()
            }

        override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) {
            baseClient.proxySelector.connectFailed(uri, address, error)
        }
    }

    constructor() : this(OkHttpClient(), Clock.systemUTC())

    constructor(localAccess: ProbeLocalNetworkAccess) : this(OkHttpClient(), Clock.systemUTC(), localAccess = localAccess)

    override suspend fun run(request: ProbeRunRequest, admission: ProbeAdmission): ProbeResult {
        val probe = request.config.request
        if (probe !is ProbeRequest.Http) {
            return skipped(request, SkipReason.UNSUPPORTED)
        }

        val startNanos = System.nanoTime()
        val state = RunState()
        val result = withTimeoutOrNull(request.config.timeout) {
            execute(request, probe, admission, startNanos, state)
        }
        currentCoroutineContext().ensureActive()
        return result ?: completed(
            request = request,
            startNanos = startNanos,
            state = state,
            outcome = ProbeOutcome.Failed(FailureReason.TIMEOUT),
        )
    }

    private suspend fun execute(
        request: ProbeRunRequest,
        probe: ProbeRequest.Http,
        admission: ProbeAdmission,
        startNanos: Long,
        state: RunState,
    ): ProbeResult {
        var current = probe.url
        var redirects = 0

        while (true) {
            val host = normalizeHost(current.host)
                ?: return completed(
                    request,
                    startNanos,
                    state,
                    ProbeOutcome.Failed(FailureReason.DNS),
                )
            if (probe.family != null && isIpLiteral(host) && !literalMatches(current, probe.family)) {
                return completed(
                    request,
                    startNanos,
                    state,
                    ProbeOutcome.Failed(FailureReason.DNS),
                )
            }
            if (current.scheme.equals("http", ignoreCase = true) && !cleartextPermitted(host)) {
                // Android policy blocks cleartext in release. Report an explicit unsupported
                // result instead of turning the platform policy into a false DOWN.
                return skipped(request, SkipReason.UNSUPPORTED)
            }
            if (baseClient.proxy?.type() == Proxy.Type.SOCKS) {
                return skipped(request, SkipReason.UNSUPPORTED)
            }
            if (localAccess.blocks(host)) {
                return skipped(request, SkipReason.PERMISSION_DENIED)
            }

            val attempt = ProbeAttempt(
                targetKey = ProbeTargetKey.http(current, probe.method),
                protocol = protocolOf(current),
                role = if (redirects == 0) ProbeAttemptRole.PRIMARY else ProbeAttemptRole.REDIRECT,
                endpointKey = host,
                infrastructureKey = host,
            )
            val decision = admission.verifyOperation(attempt)
            if (decision is AdmissionDecision.Denied) {
                return skipped(request, decision)
            }

            val httpRequest = try {
                val approvedUrl = if (request.mode == ProbeMode.BACKGROUND) {
                    approvalTargetFromKey(attempt.targetKey)?.url
                } else null
                Request.Builder()
                    .url(approvedUrl ?: current.toString())
                    .method(probe.method.name, null)
                    .build()
            } catch (error: IllegalArgumentException) {
                return completed(
                    request,
                    startNanos,
                    state,
                    ProbeOutcome.Failed(FailureReason.HTTP),
                )
            }
            val phaseListener = PhaseListener(state, request.diagnostics)
            val hopAdmission = HopAdmission(admission, currentCoroutineContext().job)
            val isLiteral = isIpLiteral(host)
            val client = clientFor(
                probe = probe,
                pool = poolFor(request),
                attempt = attempt,
                listener = phaseListener,
                hopAdmission = hopAdmission,
                useCustomDns = !isLiteral,
            )
            val callClient = client.newBuilder()
                .callTimeout(remainingMillis(startNanos, request.config.timeout), TimeUnit.MILLISECONDS)
                .build()
            val call = callClient.newCall(httpRequest)

            val response = try {
                executeCall(call) {
                    val route = phaseListener.selectedRoute
                        ?: throw IOException("Missing HTTP connection route")
                    if (call.isCanceled() || route.address.isUnresolved) {
                        throw IOException("No usable HTTP connection route")
                    }
                    if (localAccess.blocks(host, route.address.address)) {
                        hopAdmission.denyLocalAccess()
                    }
                    val coveredByHop = admission !is AdmissionAccounting && isLiteral &&
                        !hopAdmission.startedTransport && route.proxy.type() == Proxy.Type.DIRECT
                    if (coveredByHop) {
                        hopAdmission.ensureAllowed()
                    } else {
                        hopAdmission.onWorker {
                            hopAdmission.authorize(attempt.copy(role = ProbeAttemptRole.TRANSPORT))
                        }
                    }
                    hopAdmission.caller.ensureActive()
                    if (call.isCanceled()) throw IOException("Canceled HTTP connection")
                    hopAdmission.startedTransport = true
                    phaseListener.startTcpTiming()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val admissionDenied = hopAdmission.denied
                if (hopAdmission.localAccessDenied) {
                    return skipped(request, SkipReason.PERMISSION_DENIED)
                }
                if (admissionDenied != null) {
                    return skipped(request, admissionDenied)
                }
                if (error.hasCause<UnsupportedProxyException>()) {
                    return skipped(request, SkipReason.UNSUPPORTED)
                }
                if (error.hasCause<DnsCapacityExceededException>()) {
                    return completed(
                        request,
                        startNanos,
                        state,
                        ProbeOutcome.Inconclusive(InconclusiveReason.OS_LIMITATION),
                    )
                }
                val blocked = error.findBlockedHttpResponse()
                if (blocked != null) {
                    val until = retryAt(blocked.retryAfter, clock)
                    admission.reportRestriction(
                        attempt,
                        blocked.reason,
                        until,
                    )
                    return completed(
                        request,
                        startNanos,
                        state,
                        if (request.mode == ProbeMode.BACKGROUND && blocked.status in 300..399) {
                            ProbeOutcome.Inconclusive(InconclusiveReason.BACKGROUND_REDIRECT_BLOCKED)
                        } else {
                            ProbeOutcome.Restricted(blocked.reason, until)
                        },
                        http = HttpObservation(blocked.status),
                    )
                }
                return completed(
                    request,
                    startNanos,
                    state,
                    classifyFailure(error),
                )
            }

            response.use { received ->
                val status = received.code
                if (request.mode == ProbeMode.BACKGROUND && status in 300..399) {
                    return completed(
                        request,
                        startNanos,
                        state,
                        ProbeOutcome.Inconclusive(InconclusiveReason.BACKGROUND_REDIRECT_BLOCKED),
                        http = HttpObservation(status),
                    )
                }
                val restriction = received.httpRestrictionReason()
                if (restriction != null) {
                    val until = retryAt(received.header("Retry-After"), clock)
                    admission.reportRestriction(attempt, restriction, until)
                    return completed(
                        request,
                        startNanos,
                        state,
                        ProbeOutcome.Restricted(reason = restriction, retryAt = until),
                        http = HttpObservation(status),
                    )
                }

                if (status in REDIRECT_STATUSES) {
                    val location = received.header("Location")
                    if (location.isNullOrBlank()) {
                        return completed(
                            request,
                            startNanos,
                            state,
                            ProbeOutcome.Failed(FailureReason.HTTP),
                        )
                    }
                    if (redirects >= MAX_REDIRECTS) {
                        return completed(
                            request,
                            startNanos,
                            state,
                            ProbeOutcome.Failed(FailureReason.HTTP),
                        )
                    }
                    val next = try {
                        current.resolve(location)
                    } catch (error: IllegalArgumentException) {
                        null
                    }
                    val nextScheme = next?.scheme?.lowercase()
                    val downgrade = current.scheme.equals("https", ignoreCase = true) &&
                        nextScheme == "http"
                    if (next == null || nextScheme !in WEB_SCHEMES ||
                        next.host.isNullOrBlank() || next.userInfo != null || downgrade
                    ) {
                        return completed(
                            request,
                            startNanos,
                            state,
                            ProbeOutcome.Failed(FailureReason.HTTP),
                        )
                    }
                    current = next
                    redirects += 1
                    return@use
                }

                if (status !in probe.expected.status) {
                    return completed(
                        request,
                        startNanos,
                        state,
                        ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS),
                        http = HttpObservation(status),
                    )
                }

                state.http = HttpObservation(status)
                val marker = probe.expected.bodyMarker
                val markerMatched = try {
                    marker?.let { expected ->
                        if (probe.method == HttpMethod.HEAD || status == 204 || status == 304) {
                            false
                        } else {
                            bodyMarkerMatched(received, call, expected, request.diagnostics)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return completed(
                        request,
                        startNanos,
                        state,
                        classifyFailure(error),
                        http = HttpObservation(status),
                    )
                }
                val http = HttpObservation(status, markerMatched)
                val outcome = when {
                    markerMatched == false -> ProbeOutcome.Failed(FailureReason.UNEXPECTED_RESPONSE)
                    else -> ProbeOutcome.Matched
                }
                return completed(request, startNanos, state, outcome, http = http)
            }
        }
    }

    private fun poolFor(request: ProbeRunRequest): ConnectionPool = synchronized(poolLock) {
        val key = request.network.id.value to request.networkSessionId
        if (pooledNetwork != null && pooledNetwork != key) {
            networkPool.evictAll()
            networkPool = ConnectionPool()
        }
        pooledNetwork = key
        networkPool
    }

    private fun clientFor(
        probe: ProbeRequest.Http,
        pool: ConnectionPool,
        attempt: ProbeAttempt,
        listener: PhaseListener,
        hopAdmission: HopAdmission,
        useCustomDns: Boolean,
    ): OkHttpClient {
        val builder = baseClient.newBuilder()
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .fastFallback(false)
            .socketFactory(transportSockets)
            .proxySelector(proxySelector)
            .protocols(listOf(Protocol.HTTP_1_1))
            .eventListener(listener)
            .addNetworkInterceptor { chain ->
                val peer = chain.connection()?.socket()?.inetAddress
                if (peer != null && localAccess.blocks(attempt.endpointKey, peer)) {
                    hopAdmission.denyLocalAccess()
                }
                hopAdmission.chargeReusedRequest(attempt)
                chain.proceedWithoutRestrictionFollowUp()
            }
        if (useCustomDns) {
            builder.dns(Dns { hostname ->
                val host = normalizeHost(hostname) ?: throw UnknownHostException(hostname)
                if (localAccess.blocks(host)) hopAdmission.denyLocalAccess()
                hopAdmission.onWorker {
                    hopAdmission.authorize(
                        ProbeAttempt(
                            targetKey = ProbeTargetKey.dnsBootstrap(host),
                            protocol = ProbeProtocol.DNS_SYSTEM,
                            role = ProbeAttemptRole.DNS_BOOTSTRAP,
                            endpointKey = host,
                            infrastructureKey = SYSTEM_DNS,
                        ),
                    )
                    val addresses = resolver.resolve(host, probe.family)
                        .filter { address -> probe.family == null || address.family() == probe.family }
                    if (addresses.isEmpty()) throw UnknownHostException(hostname)
                    addresses
                }
            })
        }
        return builder.build()
    }

    private suspend fun executeCall(call: Call, authorizeTransport: () -> Unit): Response =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    // fastFallback is disabled, so synchronous execute and socket creation share this worker.
                    beforeConnect.set(authorizeTransport)
                    val response = call.execute()
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.success(response))
                    } else {
                        response.close()
                    }
                } catch (error: Throwable) {
                    continuation.resumeWith(Result.failure(error))
                } finally {
                    beforeConnect.remove()
                }
            }
        }

    private suspend fun bodyMarkerMatched(
        response: Response,
        call: Call,
        marker: String,
        diagnostics: DiagnosticRecorder,
    ): Boolean =
        withContext(Dispatchers.IO) {
            // shortcut: only the first 64 KiB is searched; scanning the full body risks unbounded reads.
            suspendCancellableCoroutine { continuation ->
                val context = continuation.context
                continuation.invokeOnCancellation {
                    call.cancel()
                    runCatching { response.close() }
                }
                try {
                    val markerBytes = marker.toByteArray(Charsets.UTF_8)
                    if (markerBytes.isEmpty() || markerBytes.size > MAX_BODY_BYTES) {
                        continuation.resumeWith(Result.success(false))
                        return@suspendCancellableCoroutine
                    }
                    val body = ByteArray(MAX_BODY_BYTES)
                    var total = 0
                    val input = response.body.byteStream()
                    while (total < MAX_BODY_BYTES) {
                        context.ensureActive()
                        val read = input.read(body, total, MAX_BODY_BYTES - total)
                        if (read < 0) break
                        total += read
                        diagnostics.transfer(TransferLayer.HTTP_BODY, DiagnosticSource.HTTP_CLIENT, received = read)
                    }
                    continuation.resumeWith(
                        Result.success(indexOfKmp(body, total, markerBytes, context) >= 0),
                    )
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                }
            }
        }

    private fun indexOfKmp(
        haystack: ByteArray,
        length: Int,
        needle: ByteArray,
        context: kotlin.coroutines.CoroutineContext,
    ): Int {
        if (needle.size > length) return -1
        val prefix = IntArray(needle.size)
        var matched = 0
        for (index in 1 until needle.size) {
            while (matched > 0 && needle[index] != needle[matched]) {
                matched = prefix[matched - 1]
            }
            if (needle[index] == needle[matched]) matched += 1
            prefix[index] = matched
        }
        matched = 0
        for (index in 0 until length) {
            if (index and 0xFFF == 0) context.ensureActive()
            while (matched > 0 && haystack[index] != needle[matched]) {
                matched = prefix[matched - 1]
            }
            if (haystack[index] == needle[matched]) matched += 1
            if (matched == needle.size) return index - needle.size + 1
        }
        return -1
    }

    private class AdmissionDeniedException : ProtocolException("admission denied")

    private class UnsupportedProxyException : IOException("SOCKS proxy routes cannot be admitted")

    private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean =
        generateSequence(this) { it.cause }.any { it is T }

    private fun classifyFailure(error: Throwable): ProbeOutcome {
        val chain = generateSequence(error) { it.cause }.toList()
        return when {
            chain.any { it is UnknownHostException } ->
                ProbeOutcome.Failed(FailureReason.DNS)
            chain.any { it is SSLException } ->
                ProbeOutcome.Failed(FailureReason.TLS)
            chain.any { it is SocketTimeoutException || it is InterruptedIOException } ->
                ProbeOutcome.Failed(FailureReason.TIMEOUT)
            chain.any { it.isPermissionDenied() } ->
                ProbeOutcome.Inconclusive(InconclusiveReason.PERMISSION_DENIED)
            chain.any { it is NoRouteToHostException } ->
                ProbeOutcome.Failed(FailureReason.UNREACHABLE)
            chain.any { it is ConnectException } ->
                ProbeOutcome.Failed(FailureReason.REFUSED)
            chain.any { it is ProtocolException } ->
                ProbeOutcome.Failed(FailureReason.HTTP)
            else -> ProbeOutcome.Failed(FailureReason.TCP)
        }
    }

    private fun completed(
        request: ProbeRunRequest,
        startNanos: Long,
        state: RunState,
        outcome: ProbeOutcome,
        http: HttpObservation? = null,
    ): ProbeResult.Completed {
        val snapshot = synchronized(state.phases) { state.phases.toMap() }
        val elapsed = (System.nanoTime() - startNanos).nanoseconds
        return ProbeResult.Completed(
            context = request.context,
            recordedAt = Instant.now(),
            timing = ProbeTiming(
                elapsed = elapsed,
                phases = snapshot,
            ),
            outcome = outcome,
            observations = ProbeObservations(
                connectedIpFamily = state.connectedIpFamily,
                http = http ?: state.http,
            ),
        )
    }

    private fun skipped(request: ProbeRunRequest, reason: SkipReason): ProbeResult.Skipped =
        ProbeResult.Skipped(
            context = request.context,
            recordedAt = Instant.now(),
            reason = reason,
        )

    private fun skipped(
        request: ProbeRunRequest,
        decision: AdmissionDecision.Denied,
    ): ProbeResult.Skipped = ProbeResult.Skipped(
        context = request.context,
        recordedAt = Instant.now(),
        reason = decision.reason,
        nextAllowedAt = decision.nextAllowedAt,
    )

    private fun literalMatches(uri: URI, family: IpFamily): Boolean {
        val address = try {
            InetAddress.getByName(normalizeHost(uri.host) ?: return false)
        } catch (error: Exception) {
            return false
        }
        return address.family() == family
    }

    private fun remainingMillis(startNanos: Long, timeout: Duration): Long {
        val remaining = timeout.inWholeNanoseconds -
            (System.nanoTime() - startNanos).coerceAtLeast(0L)
        return (remaining / 1_000_000L).coerceAtLeast(1L)
    }

    private fun normalizeHost(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        val withoutBrackets = if (trimmed.length >= 2 && trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        val normalized = withoutBrackets.removeSuffix(".").lowercase()
        return normalized.takeIf { it.isNotEmpty() }
    }

    private fun isIpLiteral(value: String): Boolean {
        val ipv4 = IPV4.matches(value) && value.split('.').all { it.toIntOrNull() in 0..255 }
        return ipv4 || value.count { it == ':' } >= 2
    }

    private fun InetAddress.family(): IpFamily =
        if (this is Inet4Address) IpFamily.IPV4 else IpFamily.IPV6

    private fun Throwable.isPermissionDenied(): Boolean =
        this is SecurityException ||
            (this is SocketException && message?.let { text ->
                text.contains("EACCES", ignoreCase = true) ||
                    text.contains("EPERM", ignoreCase = true) ||
                    text.contains("permission denied", ignoreCase = true)
            } == true)

    private class PhaseListener(
        private val state: RunState,
        private val diagnostics: DiagnosticRecorder,
    ) : EventListener() {
        var selectedRoute: SelectedRoute? = null
            private set
        private var dnsStart = 0L
        private var tcpStart = 0L
        private var tlsStart = 0L
        private var firstByteStart = 0L

        override fun dnsStart(call: Call, domainName: String) {
            dnsStart = System.nanoTime()
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            diagnostics.systemResolution(domainName, inetAddressList)
            record(ProbePhase.DNS, dnsStart)
            dnsStart = 0
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            // In OkHttp 5.5.1 this route event precedes SocketFactory.createSocket() within
            // the same connect plan. Keep the listener limited to observation.
            selectedRoute = SelectedRoute(inetSocketAddress, proxy)
        }

        fun startTcpTiming() {
            tcpStart = System.nanoTime()
        }

        override fun connectEnd(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?,
        ) {
            // For TLS, TCP is recorded at secureConnectStart so the handshake is not counted twice.
            if (tcpStart != 0L) diagnostics.stage(DiagnosticStage.CONNECT, DiagnosticSource.SOCKET, StageOutcome.SUCCEEDED)
            record(ProbePhase.TCP_CONNECT, tcpStart)
            tcpStart = 0
        }

        override fun connectFailed(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?,
            ioe: IOException,
        ) {
            val failure = when {
                ioe is SocketTimeoutException -> FailureReason.TIMEOUT
                tlsStart != 0L -> FailureReason.TLS
                else -> FailureReason.TCP
            }
            if (tcpStart != 0L) diagnostics.httpStageFailure(call, DiagnosticStage.CONNECT, DiagnosticSource.SOCKET, failure)
            if (tlsStart != 0L) {
                diagnostics.httpStageFailure(call, DiagnosticStage.TLS, DiagnosticSource.TLS_PROVIDER, failure)
                diagnostics.tls(
                    TlsFact(
                        hostname = call.request().url.host,
                        certificateFailure = ioe.diagnosticCertificateFailure(),
                        gap = DiagnosticGap.RESPONSE_NOT_OBSERVED,
                    ),
                )
            }
            record(ProbePhase.TCP_CONNECT, tcpStart)
            tcpStart = 0
            record(ProbePhase.TLS_HANDSHAKE, tlsStart)
            tlsStart = 0
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            val socket = connection.socket()
            socket.inetAddress?.let { address ->
                state.connectedIpFamily = if (address is Inet4Address) IpFamily.IPV4 else IpFamily.IPV6
                diagnostics.peer(address.remotePeer(socket.port, viaProxy = connection.route().proxy.type() != Proxy.Type.DIRECT))
            }
            val handshake = connection.handshake() ?: return
            val ssl = socket as? SSLSocket
            val alpn = ssl?.observedAlpn()
            val sni = ssl?.observedSni()
            diagnostics.tls(
                TlsFact(
                    hostname = call.request().url.host,
                    sni = sni,
                    version = handshake.tlsVersion.javaName,
                    alpn = alpn,
                    cipherSuite = handshake.cipherSuite.javaName,
                    gap = DiagnosticGap.API_UNAVAILABLE.takeIf { alpn == null || sni == null },
                ),
            )
        }

        override fun secureConnectStart(call: Call) {
            diagnostics.stage(DiagnosticStage.CONNECT, DiagnosticSource.SOCKET, StageOutcome.SUCCEEDED)
            record(ProbePhase.TCP_CONNECT, tcpStart)
            tcpStart = 0
            tlsStart = System.nanoTime()
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            if (handshake != null) diagnostics.stage(DiagnosticStage.TLS, DiagnosticSource.TLS_PROVIDER, StageOutcome.SUCCEEDED)
            record(ProbePhase.TLS_HANDSHAKE, tlsStart)
            tlsStart = 0
        }

        override fun requestHeadersEnd(call: Call, request: Request) {
            firstByteStart = System.nanoTime()
        }

        override fun responseHeadersStart(call: Call) {
            // OkHttp 5.5.1 calls this after readResponseHeaders parses the header block.
            // The phase is therefore response-header latency, an approximation of TTFB,
            // not the first response-body byte.
            record(ProbePhase.HTTP_FIRST_BYTE, firstByteStart)
            firstByteStart = 0
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            diagnostics.stage(DiagnosticStage.HTTP, DiagnosticSource.HTTP_CLIENT, StageOutcome.RESPONSE)
            diagnostics.http(HttpReplyFact(response.code, response.protocol.toString()))
            state.http = HttpObservation(response.code)
            if (response.code in 300..399) {
                val origin = response.header("Location")?.let { location ->
                    runCatching {
                        URI.create(response.request.url.toString()).resolve(location).diagnosticOrigin()
                    }.getOrNull()
                }
                diagnostics.redirect(RedirectFact(response.code, origin))
            }
        }

        override fun callFailed(call: Call, ioe: IOException) {
            if (dnsStart != 0L) {
                diagnostics.httpStageFailure(call, DiagnosticStage.DNS, DiagnosticSource.SYSTEM_RESOLVER, FailureReason.DNS)
            } else if (firstByteStart != 0L) {
                val failure = if (ioe is InterruptedIOException) FailureReason.TIMEOUT else FailureReason.HTTP
                diagnostics.httpStageFailure(call, DiagnosticStage.HTTP, DiagnosticSource.HTTP_CLIENT, failure)
            }
        }

        private fun record(phase: ProbePhase, startNanos: Long) {
            if (startNanos == 0L) return
            val duration = (System.nanoTime() - startNanos).nanoseconds
            synchronized(state.phases) {
                state.phases[phase] = (state.phases[phase] ?: Duration.ZERO) + duration
            }
        }
    }

    private class RunState {
        val phases: MutableMap<ProbePhase, Duration> = mutableMapOf()
        @Volatile var connectedIpFamily: IpFamily? = null
        @Volatile var http: HttpObservation? = null
    }

    private data class SelectedRoute(val address: InetSocketAddress, val proxy: Proxy)

    private class HopAdmission(private val admission: ProbeAdmission, val caller: Job) {
        var denied: AdmissionDecision.Denied? = null
            private set
        var localAccessDenied = false
            private set
        var startedTransport = false

        fun <T> onWorker(block: suspend () -> T): T =
            // Let the enclosing run cancel this work. A route failure belongs to OkHttp's
            // control flow and must not cancel the enclosing coroutine as a failed child.
            runBlocking(caller) { runCatching { block() } }.getOrThrow()

        fun chargeReusedRequest(attempt: ProbeAttempt) {
            if (admission is AdmissionAccounting && !startedTransport) {
                onWorker { authorize(attempt) }
            }
        }

        fun ensureAllowed() {
            if (denied != null || localAccessDenied) throw AdmissionDeniedException()
        }

        fun denyLocalAccess(): Nothing {
            localAccessDenied = true
            throw AdmissionDeniedException()
        }

        suspend fun authorize(attempt: ProbeAttempt) {
            ensureAllowed()
            val decision = admission.authorize(attempt)
            if (decision is AdmissionDecision.Denied) denied = decision
            ensureAllowed()
        }
    }

    private class TransportSocketFactory(
        private val delegate: SocketFactory,
        private val beforeConnect: ThreadLocal<() -> Unit>,
    ) : SocketFactory() {
        override fun createSocket(): Socket {
            val authorize = beforeConnect.get() ?: throw IOException("Missing HTTP transport admission")
            authorize()
            return delegate.createSocket()
        }

        // OkHttp supplies the resolved address to the unconnected socket itself.
        override fun createSocket(host: String, port: Int): Socket = connectedSocketUnsupported()

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connectedSocketUnsupported()

        override fun createSocket(host: InetAddress, port: Int): Socket = connectedSocketUnsupported()

        override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connectedSocketUnsupported()

        private fun connectedSocketUnsupported(): Nothing = throw SocketException("Expected an unconnected socket")
    }

    internal companion object {
        private const val MAX_REDIRECTS = 3
        private const val SYSTEM_DNS = "system-dns"
        const val MAX_BODY_BYTES = 64 * 1024
        private val WEB_SCHEMES = setOf("http", "https")
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    }
}

internal fun retryAt(header: String?, clock: Clock): Instant? {
    val value = header?.trim() ?: return null
    value.toLongOrNull()?.let { seconds ->
        if (seconds >= 0) {
            return try {
                clock.instant().plusSeconds(seconds)
            } catch (error: Exception) {
                null
            }
        }
    }
    return try {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
    } catch (error: Exception) {
        null
    }
}
