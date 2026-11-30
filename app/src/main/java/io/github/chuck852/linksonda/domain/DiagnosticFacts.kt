package io.github.chuck852.linksonda.domain

import kotlinx.serialization.Serializable

enum class DiagnosticSource { CONFIGURATION, SYSTEM_RESOLVER, DNS_WIRE, SOCKET, TLS_PROVIDER, HTTP_CLIENT, PING_PROCESS }
enum class DiagnosticStage { DNS, CONNECT, TLS, HTTP, ICMP }
enum class StageOutcome { RESPONSE, SUCCEEDED, FAILED, INTERRUPTED }
enum class DiagnosticGap {
    NOT_APPLICABLE, API_UNAVAILABLE, BEFORE_MEASUREMENT, RESPONSE_NOT_OBSERVED, PARTIAL_CAPTURE,
}
enum class DiagnosticInterruption { NETWORK_CHANGED, CANCELLED, CONTROL_CHANNEL_LOST }

@Serializable
data class StageFact(
    val stage: DiagnosticStage,
    val outcome: StageOutcome,
    val source: DiagnosticSource,
    val failure: FailureReason? = null,
)

@Serializable
data class DnsAnswerFact(val owner: String, val type: Int, val value: String, val ttlSeconds: Long? = null)

@Serializable
data class DnsFact(
    val question: DnsQuestion,
    val source: DiagnosticSource,
    val via: ProbeProtocol? = null,
    val responseCode: Int? = null,
    val answers: List<DnsAnswerFact> = emptyList(),
    val truncated: Boolean? = null,
    val authoritative: Boolean? = null,
    val authenticatedData: Boolean? = null,
    val gap: DiagnosticGap? = null,
)

@Serializable
data class SystemResolutionFact(
    val hostname: String,
    val addresses: List<String>,
    val gap: DiagnosticGap = DiagnosticGap.API_UNAVAILABLE,
    val source: DiagnosticSource = DiagnosticSource.SYSTEM_RESOLVER,
)

enum class PeerTransport { STREAM, DATAGRAM }

@Serializable
data class RemotePeer(
    val ip: String,
    val family: IpFamily,
    val port: Int?,
    val source: DiagnosticSource = DiagnosticSource.SOCKET,
    val viaProxy: Boolean = false,
    val transport: PeerTransport = PeerTransport.STREAM,
)

enum class CertificateFailure { EXPIRED, NOT_YET_VALID, TRUST_OR_VALIDATION, PEER_IDENTITY }

@Serializable
data class TlsFact(
    val hostname: String,
    val sni: String? = null,
    val version: String? = null,
    val alpn: String? = null,
    val cipherSuite: String? = null,
    val certificateFailure: CertificateFailure? = null,
    val gap: DiagnosticGap? = null,
    val source: DiagnosticSource = DiagnosticSource.TLS_PROVIDER,
)

@Serializable
data class HttpReplyFact(
    val statusCode: Int,
    val protocol: String?,
    val source: DiagnosticSource = DiagnosticSource.HTTP_CLIENT,
)

@Serializable
data class RedirectFact(
    val statusCode: Int,
    // Retain the destination origin only. Userinfo, paths, query strings and fragments can carry secrets.
    val destinationOrigin: String?,
    val source: DiagnosticSource = DiagnosticSource.HTTP_CLIENT,
)

enum class TransferLayer { DNS_MESSAGE, HTTP_BODY }

@Serializable
data class TransferFact(
    val layer: TransferLayer,
    val sentBytes: Long,
    val receivedBytes: Long,
    val source: DiagnosticSource,
)

/** Availability and origin of facts only. Byte counts cover the listed application-layer data. */
@Serializable
data class DiagnosticFacts(
    val stages: List<StageFact> = emptyList(),
    val dns: List<DnsFact> = emptyList(),
    val systemResolutions: List<SystemResolutionFact> = emptyList(),
    val peers: List<RemotePeer> = emptyList(),
    val peerGap: DiagnosticGap? = null,
    val tls: List<TlsFact> = emptyList(),
    val tlsGap: DiagnosticGap? = null,
    val http: List<HttpReplyFact> = emptyList(),
    val httpGap: DiagnosticGap? = null,
    val redirects: List<RedirectFact> = emptyList(),
    val transfer: List<TransferFact> = emptyList(),
    val transferGap: DiagnosticGap? = null,
    val evidenceGap: DiagnosticGap? = null,
    val interruption: DiagnosticInterruption? = null,
)

/** Bounded thread-safe recorder shared by the runner and its request-scoped callbacks. */
internal class DiagnosticRecorder {
    private val stages = mutableListOf<StageFact>()
    private val dns = mutableListOf<DnsFact>()
    private val resolutions = mutableListOf<SystemResolutionFact>()
    private val peers = mutableListOf<RemotePeer>()
    private val tls = mutableListOf<TlsFact>()
    private val http = mutableListOf<HttpReplyFact>()
    private val redirects = mutableListOf<RedirectFact>()
    private val transfer = mutableMapOf<TransferLayer, TransferFact>()
    private var limitReached = false

    @Synchronized fun stage(value: StageFact) = add(stages, value)
    @Synchronized fun dns(value: DnsFact) = add(dns, value)
    @Synchronized fun resolution(value: SystemResolutionFact) = add(resolutions, value)
    @Synchronized fun peer(value: RemotePeer) = add(peers, value)
    @Synchronized fun tls(value: TlsFact) = add(tls, value)
    @Synchronized fun http(value: HttpReplyFact) = add(http, value)
    @Synchronized fun redirect(value: RedirectFact) = add(redirects, value)

    @Synchronized
    fun transfer(layer: TransferLayer, source: DiagnosticSource, sent: Int = 0, received: Int = 0) {
        val current = transfer[layer]
        transfer[layer] = TransferFact(
            layer,
            (current?.sentBytes ?: 0) + sent,
            (current?.receivedBytes ?: 0) + received,
            source,
        )
    }

    @Synchronized fun observedTransfers(): List<TransferFact> = transfer.values.toList()

    @Synchronized
    fun snapshot(
        config: ProbeConfig,
        protocol: ProbeProtocol,
        interruption: DiagnosticInterruption? = null,
        beforeMeasurement: Boolean = false,
    ): DiagnosticFacts {
        val request = config.request
        val usesTls = protocol in setOf(ProbeProtocol.TLS, ProbeProtocol.HTTPS, ProbeProtocol.DOH, ProbeProtocol.DOT)
        val usesHttp = protocol in setOf(ProbeProtocol.HTTP, ProbeProtocol.HTTPS, ProbeProtocol.DOH)
        val hasVisibleTransfer = usesHttp || protocol in setOf(ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP, ProbeProtocol.DOT)
        val question = when (request) {
            is ProbeRequest.SystemDns -> request.question
            is ProbeRequest.DirectDns -> request.question
            is ProbeRequest.DnsOverHttps -> request.question
            is ProbeRequest.DnsOverTls -> request.question
            else -> null
        }
        val hasEvidence = stages.isNotEmpty() || dns.isNotEmpty() || peers.isNotEmpty() ||
            tls.isNotEmpty() || http.isNotEmpty() || transfer.isNotEmpty()
        val missing = if (beforeMeasurement && !hasEvidence) {
            DiagnosticGap.BEFORE_MEASUREMENT
        } else {
            DiagnosticGap.RESPONSE_NOT_OBSERVED
        }
        val measuredDns = if (dns.isEmpty() && question != null) {
            listOf(DnsFact(question, DiagnosticSource.CONFIGURATION, via = protocol, gap = missing))
        } else {
            dns.toList()
        }
        return DiagnosticFacts(
            stages = stages.toList(),
            dns = measuredDns,
            systemResolutions = resolutions.toList(),
            peers = peers.toList(),
            peerGap = when {
                peers.isNotEmpty() -> null
                protocol in setOf(ProbeProtocol.DNS_SYSTEM, ProbeProtocol.ICMP) -> DiagnosticGap.API_UNAVAILABLE
                stages.any { it.stage == DiagnosticStage.CONNECT && it.outcome == StageOutcome.SUCCEEDED } ->
                    DiagnosticGap.API_UNAVAILABLE
                else -> missing
            },
            tls = tls.toList(),
            tlsGap = when {
                tls.isNotEmpty() -> null
                usesTls -> missing
                else -> DiagnosticGap.NOT_APPLICABLE
            },
            http = http.toList(),
            httpGap = when {
                http.isNotEmpty() -> null
                usesHttp -> missing
                else -> DiagnosticGap.NOT_APPLICABLE
            },
            redirects = redirects.toList(),
            transfer = transfer.values.toList(),
            transferGap = when {
                transfer.isNotEmpty() -> DiagnosticGap.PARTIAL_CAPTURE
                hasVisibleTransfer && http.isNotEmpty() -> DiagnosticGap.PARTIAL_CAPTURE
                hasVisibleTransfer -> missing
                else -> DiagnosticGap.API_UNAVAILABLE
            },
            evidenceGap = DiagnosticGap.PARTIAL_CAPTURE.takeIf { limitReached },
            interruption = interruption,
        )
    }

    private fun <T> add(values: MutableList<T>, value: T) {
        if (values.size < MAX_ENTRIES) values.add(value) else limitReached = true
    }

    private companion object { const val MAX_ENTRIES = 64 }
}
