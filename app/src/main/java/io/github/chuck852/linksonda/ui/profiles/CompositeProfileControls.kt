package io.github.chuck852.linksonda.ui.profiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.catalog.compositeMissingGroups
import io.github.chuck852.linksonda.catalog.russiaNetworkTemplate
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.ui.components.Disclosure
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing

@Composable
internal fun CompositeProfileChoice(hasInstance: Boolean, onSelect: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Text(
                stringResource(R.string.profile_composite_russia),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.profile_composite_choice_summary), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onSelect, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (hasInstance) R.string.profile_composite_edit_instance else R.string.profile_composite_select))
            }
        }
    }
}

@Composable
internal fun CompositeProfileCoverage(profile: MonitoringProfile, onApply: (() -> Unit)?) {
    val available = profile.preset.probes.filterNot { it.id in profile.disabledProbeIds }
    val basic = available.count { it.id !in profile.extendedProbeIds }
    val missing = compositeMissingGroups(profile)
    val update = russiaNetworkTemplate().previewUpdate(profile)
    Disclosure(
        title = stringResource(R.string.profile_composite_coverage),
        summary = stringResource(R.string.profile_composite_coverage_summary, basic, available.size),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = LinkSondaSpacing.screen, vertical = LinkSondaSpacing.small),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Text(stringResource(R.string.profile_composite_region_note), style = MaterialTheme.typography.bodyMedium)
            if (missing.isNotEmpty()) {
                val labels = missing.map { compositeCoverageGroupLabel(it) }.joinToString(", ")
                Text(
                    stringResource(R.string.profile_composite_missing, labels),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                stringResource(R.string.profile_composite_template_version, checkNotNull(profile.template).version),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (update != null) {
                Text(
                    stringResource(R.string.profile_composite_update_title, update.nextVersion),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (update.added.isNotEmpty()) {
                    Text(stringResource(R.string.profile_composite_update_added, update.added.joinToString(", ")))
                }
                val retained = (update.retired + update.different).distinct()
                if (retained.isNotEmpty()) {
                    Text(stringResource(R.string.profile_composite_update_retained, retained.joinToString(", ")))
                }
                OutlinedButton(onClick = { onApply?.invoke() }, enabled = onApply != null) {
                    Text(stringResource(R.string.profile_composite_apply_update))
                }
            }
        }
    }
}

@Composable
fun compositeCoverageGroupLabel(key: String): String {
    val label = when (key) {
        "ru-public-web" -> R.string.profile_composite_group_ru_public_web
        "ru-operator-web" -> R.string.profile_composite_group_ru_operator_web
        "system-dns" -> R.string.profile_composite_group_system_dns
        "ru-hosting-tls" -> R.string.profile_composite_group_ru_hosting
        "external-https" -> R.string.profile_composite_group_external_https
        "independent-dns" -> R.string.profile_composite_group_independent_dns
        else -> return key
    }
    return stringResource(label)
}
