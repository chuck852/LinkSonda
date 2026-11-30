package io.github.chuck852.linksonda.ui.profiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.catalog.CatalogTarget
import io.github.chuck852.linksonda.catalog.russiaNetworkTemplate
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.ui.components.EmptyState
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileListScreen(
    profiles: List<MonitoringProfile>,
    activeProfileId: String?,
    onCreate: () -> Unit,
    onActivate: (MonitoringProfile) -> Unit,
    onEdit: (MonitoringProfile) -> Unit,
    onCopy: (MonitoringProfile) -> Unit,
    onDelete: (MonitoringProfile) -> Unit,
    builtInPresets: List<CatalogTarget> = emptyList(),
    onCopyPreset: (CatalogTarget) -> Unit = {},
    modifier: Modifier = Modifier,
    onSelectComposite: (() -> Unit)? = null,
) {
    var pendingDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var showBuiltIn by rememberSaveable { mutableStateOf(false) }
    val pendingDelete = profiles.firstOrNull { it.id.value == pendingDeleteId }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(LinkSondaSpacing.screen),
        verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.screen),
    ) {
        if (onSelectComposite != null) {
            item("composite-profile") {
                CompositeProfileChoice(
                    hasInstance = profiles.any { it.template?.id == russiaNetworkTemplate().id },
                    onSelect = onSelectComposite,
                )
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.profile_builtin_title))
                if (builtInPresets.isNotEmpty()) {
                    TextButton(onClick = { showBuiltIn = !showBuiltIn }) {
                        Text(
                            stringResource(
                                if (showBuiltIn) {
                                    R.string.profile_builtin_hide
                                } else {
                                    R.string.profile_builtin_show
                                },
                                builtInPresets.size,
                            ),
                        )
                    }
                }
            }
        }
        if (builtInPresets.isEmpty()) {
            item {
                EmptyState(
                    title = R.string.profile_builtin_empty_title,
                    body = R.string.profile_builtin_empty_body,
                )
            }
        } else if (showBuiltIn) {
            items(builtInPresets, key = { it.catalogId }) { target ->
                BuiltInPresetCard(target = target, onCopy = { onCopyPreset(target) })
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(stringResource(R.string.profile_user_title))
                Text(
                    text = pluralStringResource(R.plurals.profile_count, profiles.size, profiles.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            Button(
                onClick = onCreate,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    text = stringResource(R.string.profile_create),
                    modifier = Modifier.padding(start = LinkSondaSpacing.small),
                )
            }
        }
        if (profiles.isEmpty()) {
            item {
                EmptyState(
                    title = R.string.profile_list_empty_title,
                    body = R.string.profile_list_empty_body,
                )
            }
        } else {
            items(profiles, key = { it.id.value }) { profile ->
                ProfileCard(
                    profile = profile,
                    isActive = profile.id.value == activeProfileId,
                    onActivate = { onActivate(profile) },
                    onEdit = { onEdit(profile) },
                    onCopy = { onCopy(profile) },
                    onDelete = { pendingDeleteId = profile.id.value },
                )
            }
        }
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                Text(
                    text = stringResource(R.string.profile_no_auto_start_note),
                    modifier = Modifier.padding(LinkSondaSpacing.large),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (pendingDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text(stringResource(R.string.profile_delete_title)) },
            text = { Text(stringResource(R.string.profile_delete_body, pendingDelete.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteId = null
                        onDelete(pendingDelete)
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuiltInPresetCard(
    target: CatalogTarget,
    onCopy: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Text(
                text = target.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.profile_preset_meta, target.protocol, target.address),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
                verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
            ) {
                Text(
                    text = stringResource(R.string.profile_preset_manual),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                target.limits.minimumInterval?.let { interval ->
                    Text(
                        text = stringResource(
                            R.string.profile_preset_interval,
                            interval.inWholeSeconds,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (target.regionGroup != "GLOBAL") {
                    Text(
                        text = stringResource(
                            R.string.profile_preset_region,
                            target.regionGroup,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedButton(onClick = onCopy) {
                Text(stringResource(R.string.profile_preset_use))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileCard(
    profile: MonitoringProfile,
    isActive: Boolean,
    onActivate: () -> Unit,
    onEdit: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = profile.name,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                horizontal = LinkSondaSpacing.small,
                                vertical = LinkSondaSpacing.extraSmall,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.profile_active),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
                verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
            ) {
                Text(
                    text = pluralStringResource(
                        R.plurals.profile_check_count,
                        profile.preset.probes.size,
                        profile.preset.probes.size,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.profile_group_count,
                        profile.groups.size,
                        profile.groups.size,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.profile_interval_short,
                        profile.schedule.interval.inWholeSeconds,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
                verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
            ) {
                if (!isActive) {
                    FilledTonalButton(onClick = onActivate) {
                        Text(stringResource(R.string.profile_activate))
                    }
                }
                OutlinedButton(onClick = onEdit) {
                    Text(stringResource(R.string.profile_edit))
                }
                OutlinedButton(onClick = onCopy) {
                    Text(stringResource(R.string.action_copy))
                }
                TextButton(onClick = onDelete) {
                    Text(stringResource(R.string.action_delete))
                }
            }
        }
    }
}
