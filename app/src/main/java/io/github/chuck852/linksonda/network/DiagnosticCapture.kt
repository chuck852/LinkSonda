package io.github.chuck852.linksonda.network

import android.os.Build
import io.github.chuck852.linksonda.domain.CertificateFailure
import io.github.chuck852.linksonda.domain.DiagnosticGap
import io.github.chuck852.linksonda.domain.DiagnosticRecorder
import io.github.chuck852.linksonda.domain.PeerTransport
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.SystemResolutionFact
import io.github.chuck852.linksonda.domain.DiagnosticSource
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.RemotePeer
import io.github.chuck852.linksonda.domain.StageFact
import io.github.chuck852.linksonda.domain.StageOutcome
import io.github.chuck852.linksonda.domain.normalizeHost
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import okhttp3.Call

internal fun InetAddress.observedIp(): String = requireNotNull(hostAddress).substringBefore('%')

internal fun InetAddress.remotePeer(
    port: Int?,
    viaProxy: Boolean = false,
    transport: PeerTransport = PeerTransport.STREAM,
) = RemotePeer(
    ip = observedIp(),
    family = if (this is Inet4Address) IpFamily.IPV4 else IpFamily.IPV6,
    port = port?.takeIf { it in 1..65535 },
    viaProxy = viaProxy,
    transport = transport,
)

internal fun DiagnosticRecorder.stage(
    stage: DiagnosticStage,
    source: DiagnosticSource,
    outcome: StageOutcome,
    failure: FailureReason? = null,
) = stage(StageFact(stage, outcome, source, failure))

internal fun Throwable.diagnosticCertificateFailure(): CertificateFailure? {
    val causes = generateSequence(this) { it.cause }.take(16).toList()
    return when {
        causes.any { it is CertificateExpiredException ||
            it is CertPathValidatorException && it.reason == CertPathValidatorException.BasicReason.EXPIRED } ->
            CertificateFailure.EXPIRED
        causes.any { it is CertificateNotYetValidException ||
            it is CertPathValidatorException && it.reason == CertPathValidatorException.BasicReason.NOT_YET_VALID } ->
            CertificateFailure.NOT_YET_VALID
        causes.any { it is SSLPeerUnverifiedException || it is CertificateException &&
            (it.message.orEmpty().contains("subject alternative", ignoreCase = true) ||
                it.message.orEmpty().startsWith("No name matching")) } -> CertificateFailure.PEER_IDENTITY
        causes.any { it is CertPathValidatorException || it is CertificateException } ->
            CertificateFailure.TRUST_OR_VALIDATION
        else -> null
    }
}

internal fun SSLSocket.observedAlpn(): String? =
    if (Build.VERSION.SDK_INT >= 29) runCatching { applicationProtocol }.getOrNull()?.takeIf { it.isNotEmpty() }
    else null

internal fun SSLSocket.observedSni(): String? =
    runCatching {
        (session as? ExtendedSSLSession)?.requestedServerNames?.filterIsInstance<SNIHostName>()?.firstOrNull()?.asciiName
    }.getOrNull()

internal fun URI.diagnosticOrigin(): String? {
    val webScheme = scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val webHost = host?.removePrefix("[")?.removeSuffix("]")?.let(::normalizeHost) ?: return null
    return URI(webScheme, null, webHost, port, null, null, null).toString()
}

internal fun DiagnosticRecorder.systemResolution(host: String, addresses: List<InetAddress>) {
    resolution(
        SystemResolutionFact(
            host,
            addresses.take(MAX_RESOLVED_ADDRESSES).map(InetAddress::observedIp),
            if (addresses.size > MAX_RESOLVED_ADDRESSES) DiagnosticGap.PARTIAL_CAPTURE else DiagnosticGap.API_UNAVAILABLE,
        ),
    )
    stage(DiagnosticStage.DNS, DiagnosticSource.SYSTEM_RESOLVER, StageOutcome.RESPONSE)
}

internal fun DiagnosticRecorder.stageFailure(stage: DiagnosticStage, source: DiagnosticSource, outcome: ProbeOutcome) {
    if (outcome is ProbeOutcome.Failed) stage(stage, source, StageOutcome.FAILED, outcome.reason)
    if (outcome is ProbeOutcome.Inconclusive) stage(stage, source, StageOutcome.INTERRUPTED)
}

private const val MAX_RESOLVED_ADDRESSES = 64

internal fun DiagnosticRecorder.httpStageFailure(
    call: Call,
    stage: DiagnosticStage,
    source: DiagnosticSource,
    reason: FailureReason?,
) {
    if (call.isCanceled() || reason == null) {
        stage(stage, source, StageOutcome.INTERRUPTED)
    } else {
        stage(stage, source, StageOutcome.FAILED, reason)
    }
}
