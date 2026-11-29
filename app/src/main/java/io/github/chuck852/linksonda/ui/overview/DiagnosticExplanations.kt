package io.github.chuck852.linksonda.ui.overview

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.domain.DiagnosticBasis
import io.github.chuck852.linksonda.domain.HypothesisKind
import io.github.chuck852.linksonda.domain.ProbeDiagnostic
import io.github.chuck852.linksonda.domain.ProbeDiagnosticEvidence
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.ui.checks.display
import io.github.chuck852.linksonda.ui.checks.label
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing

@Composable
internal fun DiagnosticExplanations(diagnostics: List<ProbeDiagnostic>) {
    val context = diagnostics.firstOrNull() ?: return
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionHeader(stringResource(R.string.diagnostics_title), Modifier.weight(1f))
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.diagnostics_hide else R.string.diagnostics_show))
                }
            }
            if (expanded) {
                val network = context.network?.let { snapshot ->
                    val summary = NetworkUiSummary(true, snapshot.transports, snapshot.validation)
                    stringResource(R.string.diagnostics_network, networkText(summary), snapshot.id.value)
                } ?: networkText(NetworkUiSummary())
                Text(
                    stringResource(R.string.diagnostics_context, network, context.evaluatedAt.display()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (diagnostic in diagnostics) {
                    HorizontalDivider()
                    DiagnosticRule(diagnostic)
                }
            }
        }
    }
}

@Composable
private fun DiagnosticRule(diagnostic: ProbeDiagnostic) {
    Column(verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall)) {
        Text(
            stringResource(diagnostic.kind.title()),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        Text(stringResource(diagnostic.basis.description(diagnostic.kind)), style = MaterialTheme.typography.bodyMedium)
        diagnostic.basis.limit()?.let { limit ->
            Text(
                stringResource(limit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (diagnostic.basis == DiagnosticBasis.ANDROID_CAPTIVE_PORTAL) {
            diagnostic.network?.let { network ->
                Text(
                    stringResource(R.string.diagnostics_android_observed, network.capturedAt.display()),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        for (item in diagnostic.evidence) {
            DiagnosticObservation(item)
        }
    }
}

@Composable
private fun DiagnosticObservation(item: ProbeDiagnosticEvidence) {
    val outcome = when (val result = item.result.outcome) {
        ProbeOutcome.Matched -> stringResource(R.string.result_matched)
        is ProbeOutcome.Failed -> stringResource(R.string.result_failed, stringResource(result.reason.label()))
        is ProbeOutcome.Restricted -> stringResource(R.string.result_restricted, stringResource(result.reason.label()))
        is ProbeOutcome.Inconclusive -> stringResource(R.string.result_inconclusive, stringResource(result.reason.label()))
    }
    val observations = item.result.observations
    val facts = mutableListOf(outcome)
    observations.http?.let { facts += stringResource(R.string.diagnostics_http_response, it.statusCode) }
    observations.dns?.responseCode?.let { facts += stringResource(R.string.diagnostics_dns_response, it) }
    observations.connectedIpFamily?.let { facts += stringResource(it.label()) }
    item.result.timing.phases[ProbePhase.TLS_HANDSHAKE]?.let {
        facts += stringResource(R.string.diagnostics_tls_phase, it.display())
    }
    Text(
        stringResource(
            R.string.diagnostics_observation,
            item.probeName,
            item.groupName,
            stringResource(item.protocol.diagnosticLabel()),
            item.result.recordedAt.display(),
        ),
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(top = LinkSondaSpacing.extraSmall),
    )
    Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
}

@StringRes
private fun HypothesisKind.title(): Int = when (this) {
    HypothesisKind.DNS_FAILURE -> R.string.diagnostics_dns_title
    HypothesisKind.PROTOCOL_FILTERING -> R.string.diagnostics_tls_title
    HypothesisKind.CAPTIVE_PORTAL -> R.string.diagnostics_portal_title
    HypothesisKind.REGIONAL_RESTRICTION -> R.string.diagnostics_regional_title
    HypothesisKind.SERVICE_FAILURE -> R.string.diagnostics_service_title
}

@StringRes
private fun DiagnosticBasis.description(kind: HypothesisKind): Int = when (this) {
    DiagnosticBasis.INSUFFICIENT -> when (kind) {
        HypothesisKind.DNS_FAILURE -> R.string.diagnostics_dns_insufficient
        HypothesisKind.PROTOCOL_FILTERING -> R.string.diagnostics_tls_insufficient
        HypothesisKind.CAPTIVE_PORTAL -> R.string.diagnostics_portal_insufficient
        HypothesisKind.REGIONAL_RESTRICTION -> R.string.diagnostics_regional_insufficient
        HypothesisKind.SERVICE_FAILURE -> R.string.diagnostics_service_insufficient
    }
    DiagnosticBasis.SYSTEM_DNS_CONTRAST -> R.string.diagnostics_dns_basis
    DiagnosticBasis.TCP_TLS_CONTRAST -> R.string.diagnostics_tls_basis
    DiagnosticBasis.ANDROID_CAPTIVE_PORTAL -> R.string.diagnostics_portal_basis
    DiagnosticBasis.HTTP_SERVER_ERROR -> R.string.diagnostics_service_basis
}

@StringRes
private fun DiagnosticBasis.limit(): Int? = when (this) {
    DiagnosticBasis.INSUFFICIENT -> null
    DiagnosticBasis.SYSTEM_DNS_CONTRAST -> R.string.diagnostics_dns_limit
    DiagnosticBasis.TCP_TLS_CONTRAST -> R.string.diagnostics_tls_limit
    DiagnosticBasis.ANDROID_CAPTIVE_PORTAL -> R.string.diagnostics_portal_limit
    DiagnosticBasis.HTTP_SERVER_ERROR -> R.string.diagnostics_service_limit
}

@StringRes
private fun ProbeProtocol.diagnosticLabel(): Int = when (this) {
    ProbeProtocol.TCP -> R.string.protocol_tcp_connect
    ProbeProtocol.TLS -> R.string.protocol_tls_handshake
    ProbeProtocol.HTTP -> R.string.protocol_http
    ProbeProtocol.HTTPS -> R.string.protocol_https
    ProbeProtocol.DNS_SYSTEM -> R.string.protocol_system_dns
    ProbeProtocol.DNS_UDP -> R.string.protocol_dns_udp
    ProbeProtocol.DNS_TCP -> R.string.protocol_dns_tcp
    ProbeProtocol.DOH -> R.string.protocol_doh
    ProbeProtocol.DOT -> R.string.protocol_dot
    ProbeProtocol.ICMP -> R.string.protocol_icmp
}
