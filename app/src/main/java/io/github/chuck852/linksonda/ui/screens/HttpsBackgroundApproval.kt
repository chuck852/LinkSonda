package io.github.chuck852.linksonda.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.network.AdmissionPolicy
import io.github.chuck852.linksonda.network.UserHttpsApprovalTarget
import io.github.chuck852.linksonda.ui.components.LabeledValue
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val approvalPolicy = AdmissionPolicy()

@Composable
internal fun HttpsBackgroundApprovalCard(
    target: UserHttpsApprovalTarget,
    approved: Boolean,
    onChange: suspend (Boolean) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var confirming by rememberSaveable(target.targetKey) { mutableStateOf(false) }
    var saving by remember(target.targetKey) { mutableStateOf(false) }
    var failed by rememberSaveable(target.targetKey) { mutableStateOf(false) }
    var revoked by rememberSaveable(target.targetKey) { mutableStateOf(false) }

    fun changeApproval(allow: Boolean) {
        if (saving) return
        confirming = false
        failed = false
        saving = true
        scope.launch {
            try {
                val saved = saveApproval { onChange(allow) }
                failed = !saved
                if (saved) revoked = !allow
            } finally {
                saving = false
            }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            SectionHeader(stringResource(R.string.https_background_approval_title))
            Text(
                text = stringResource(
                    when {
                        approved -> R.string.https_background_approval_allowed
                        revoked -> R.string.https_background_approval_revoked
                        else -> R.string.https_background_approval_missing
                    },
                ),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleSmall,
            )
            ApprovalRequest(target)
            ApprovalLimits()
            if (failed) ApprovalError()
            if (approved) {
                OutlinedButton(onClick = { changeApproval(false) }, enabled = !saving) {
                    Text(stringResource(R.string.https_background_approval_revoke))
                }
            } else {
                OutlinedButton(onClick = { confirming = true }, enabled = !saving) {
                    Text(stringResource(R.string.https_background_approval_allow))
                }
            }
        }
    }

    if (confirming && !approved) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.https_background_approval_confirm_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
                ) {
                    ApprovalRequest(target)
                    ApprovalLimits()
                    Text(stringResource(R.string.https_background_approval_attestation))
                }
            },
            confirmButton = {
                Button(onClick = { changeApproval(true) }, enabled = !saving) {
                    Text(stringResource(R.string.https_background_approval_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
internal fun ApprovedHttpsRequestsSection(
    targets: List<UserHttpsApprovalTarget>,
    onRevoke: suspend (String) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saved by rememberSaveable { mutableStateOf<Boolean?>(null) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
        ) {
            SectionHeader(stringResource(R.string.https_background_approval_settings_title))
            if (targets.isEmpty()) {
                Text(
                    text = stringResource(R.string.https_background_approval_settings_empty),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Text(
                    text = stringResource(R.string.https_background_approval_settings_summary),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            when (saved) {
                true -> Text(
                    text = stringResource(R.string.https_background_approval_revoked),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                )
                false -> ApprovalError()
                null -> Unit
            }
            targets.forEach { target ->
                key(target.targetKey) {
                    HorizontalDivider()
                    ApprovalRequest(target)
                    OutlinedButton(
                        enabled = !saving,
                        onClick = {
                            if (!saving) {
                                saving = true
                                saved = null
                                scope.launch {
                                    try {
                                        saved = saveApproval { onRevoke(target.targetKey) }
                                    } finally {
                                        saving = false
                                    }
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.https_background_approval_revoke))
                    }
                }
            }
        }
    }
}

@Composable
private fun ApprovalRequest(target: UserHttpsApprovalTarget) {
    LabeledValue(
        label = stringResource(R.string.https_background_approval_request, target.method.name),
        value = target.url,
        valueFontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun ApprovalLimits() {
    Text(
        text = stringResource(
            R.string.https_background_approval_limits,
            approvalPolicy.groupMinimumInterval.inWholeSeconds,
            approvalPolicy.endpointDailyLimit,
            approvalPolicy.groupDailyLimit,
            approvalPolicy.globalDailyLimit,
            approvalPolicy.globalPerMinute,
        ),
        style = MaterialTheme.typography.bodyMedium,
    )
    Text(
        text = stringResource(R.string.https_background_approval_limit_details),
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun ApprovalError() {
    Text(
        text = stringResource(R.string.https_background_approval_error),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}

private suspend fun saveApproval(change: suspend () -> Boolean): Boolean = try {
    change()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
