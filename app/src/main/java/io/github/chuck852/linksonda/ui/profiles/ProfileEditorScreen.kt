package io.github.chuck852.linksonda.ui.profiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.catalog.russiaNetworkTemplate
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.ui.checks.toProtocol
import io.github.chuck852.linksonda.ui.checks.label
import io.github.chuck852.linksonda.ui.components.Disclosure
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileEditorScreen(
    profile: MonitoringProfile,
    isBusy: Boolean,
    canSave: Boolean,
    onSave: (MonitoringProfile) -> Unit,
    onRenameGroup: (oldName: String, newName: String) -> Unit,
    onEditCheck: (ProbeConfig) -> Unit,
    onDeleteCheck: (ProbeConfig) -> Unit,
    onAddCheck: () -> Unit,
    modifier: Modifier = Modifier,
    pendingProbeId: ProbeId? = null,
    onSetProbeEnabled: ((ProbeId, Boolean) -> Unit)? = null,
    onApplyTemplate: ((MonitoringProfile) -> Unit)? = null,
    onSetProbeExtended: ((ProbeId, Boolean) -> Unit)? = null,
) {
    var state by rememberSaveable(profile.id.value, stateSaver = ProfileEditorStateSaver) {
        mutableStateOf(ProfileEditorState.from(profile))
    }
    var showValidation by rememberSaveable(profile.id.value) { mutableStateOf(false) }
    var groupToRename by rememberSaveable { mutableStateOf<String?>(null) }
    var checkToDelete by rememberSaveable { mutableStateOf<String?>(null) }
    val validation = state.validate(profile)
    val errors = if (showValidation) validation.errors else emptyMap()
    val pendingCheck = profile.preset.probes.firstOrNull { it.id.value == checkToDelete }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    Column(modifier = modifier.fillMaxSize()) {
        Button(
            onClick = {
                showValidation = true
                val updated = validation.profile
                if (updated != null) {
                    onSave(updated)
                } else {
                    scope.launch { listState.animateScrollToItem(0) }
                }
            },
            enabled = canSave && !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = LinkSondaSpacing.screen)
                .heightIn(min = LinkSondaSpacing.minTouchTarget),
        ) {
            Text(stringResource(if (isBusy) R.string.profile_saving else R.string.profile_save))
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(LinkSondaSpacing.screen),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            item("basics") {
                ProfileBasics(
                    state = state,
                    nameError = errors[ProfileSettingsField.NAME],
                    onStateChange = { state = it },
                )
            }
            if (profile.template?.id == russiaNetworkTemplate().id) {
                item("composite-coverage") {
                    val draft = validation.profile
                    CompositeProfileCoverage(
                        profile = profile,
                        onApply = if (!isBusy && draft != null && onApplyTemplate != null) {
                            { onApplyTemplate(russiaNetworkTemplate().update(draft)) }
                        } else {
                            null
                        },
                    )
                }
            }
            item("advanced") {
                val invalid = errors.keys.any { it != ProfileSettingsField.NAME }
                Disclosure(
                    title = stringResource(R.string.profile_advanced_settings),
                    summary = if (invalid) {
                        stringResource(R.string.profile_advanced_has_errors)
                    } else {
                        val slots = state.maxConcurrentProbes.toIntOrNull() ?: profile.schedule.maxConcurrentProbes
                        pluralStringResource(
                            R.plurals.profile_advanced_summary,
                            slots,
                            state.configuredInterval ?: state.intervalSeconds,
                            slots,
                        )
                    },
                    showError = invalid,
                ) {
                    AdvancedSettings(
                        state = state,
                        errors = errors,
                        onStateChange = { state = it },
                    )
                }
            }
            if (profile.groups.isNotEmpty()) {
                item("groups") {
                    Disclosure(
                        title = stringResource(R.string.profile_groups_title),
                        summary = pluralStringResource(
                            R.plurals.profile_group_count, profile.groups.size, profile.groups.size,
                        ),
                    ) {
                        ProfileGroupRows(
                            profile = profile,
                            isBusy = isBusy,
                            onRenameGroup = { groupToRename = it },
                        )
                    }
                }
            }
            item("checks") {
                Column(verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall)) {
                    SectionHeader(stringResource(R.string.profile_checks_title))
                    if (profile.preset.probes.isEmpty()) {
                        Text(stringResource(R.string.profile_checks_empty))
                    }
                    OutlinedButton(
                        onClick = onAddCheck,
                        modifier = Modifier.fillMaxWidth().heightIn(min = LinkSondaSpacing.minTouchTarget),
                        enabled = !isBusy,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = stringResource(R.string.action_add_check),
                            modifier = Modifier.padding(start = LinkSondaSpacing.small),
                        )
                    }
                }
            }
            val groupNames = profile.groups.flatMap { group ->
                group.probeIds.map { id -> id to group.name }
            }.toMap()
            items(profile.preset.probes, key = { "probe:${it.id.value}" }) { probe ->
                ProfileCheckRow(
                    probe = probe,
                    groupName = groupNames[probe.id] ?: stringResource(R.string.profile_group_ungrouped),
                    enabled = probe.id !in profile.disabledProbeIds,
                    isBusy = isBusy,
                    isPending = probe.id == pendingProbeId,
                    onSetProbeEnabled = onSetProbeEnabled,
                    extended = probe.id in profile.extendedProbeIds,
                    onToggleExtended = onSetProbeExtended?.let { setExtended ->
                        { setExtended(probe.id, probe.id !in profile.extendedProbeIds) }
                    },
                    onEdit = { onEditCheck(probe) },
                    onDelete = { checkToDelete = probe.id.value },
                )
            }
        }
    }

    val renameTarget = groupToRename
    if (renameTarget != null) {
        RenameGroupDialog(
            profile = profile,
            oldName = renameTarget,
            onDismiss = { groupToRename = null },
            onConfirm = { newName ->
                groupToRename = null
                onRenameGroup(renameTarget, newName)
            },
        )
    }
    if (pendingCheck != null) {
        AlertDialog(
            onDismissRequest = { checkToDelete = null },
            title = { Text(stringResource(R.string.profile_delete_check_title)) },
            text = { Text(stringResource(R.string.profile_delete_check_body, pendingCheck.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        checkToDelete = null
                        onDeleteCheck(pendingCheck)
                    },
                    enabled = !isBusy,
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { checkToDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun ProfileBasics(
    state: ProfileEditorState,
    nameError: ProfileSettingsError?,
    onStateChange: (ProfileEditorState) -> Unit,
) {
    EditorCard {
        OutlinedTextField(
            value = state.name,
            onValueChange = { onStateChange(state.copy(name = it)) },
            label = { Text(stringResource(R.string.profile_name_label)) },
            isError = nameError != null,
            supportingText = nameError?.let { error -> { Text(stringResource(error.label())) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdvancedSettings(
    state: ProfileEditorState,
    errors: Map<ProfileSettingsField, ProfileSettingsError>,
    onStateChange: (ProfileEditorState) -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = LinkSondaSpacing.screen, vertical = LinkSondaSpacing.small),
        verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
    ) {
        SectionHeader(stringResource(R.string.profile_settings_title))
        Text(
            text = stringResource(R.string.profile_interval_label),
            style = MaterialTheme.typography.labelLarge,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small)) {
            for (seconds in PROFILE_INTERVAL_OPTIONS) {
                FilterChip(
                    selected = state.customInterval == null && state.intervalSeconds == seconds,
                    onClick = { onStateChange(state.copy(intervalSeconds = seconds, customInterval = null)) },
                    label = { Text(stringResource(R.string.profile_interval_option, seconds)) },
                )
            }
        }
        Text(
            text = stringResource(R.string.profile_interval_10_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        NumberField(
            value = state.customInterval.orEmpty(),
            onValueChange = { onStateChange(state.copy(customInterval = it.takeIf(String::isNotEmpty))) },
            label = stringResource(R.string.monitoring_custom_interval),
            error = errors[ProfileSettingsField.INTERVAL],
            modifier = Modifier.fillMaxWidth(),
        )
        NumberField(
            value = state.maxConcurrentProbes,
            onValueChange = { onStateChange(state.copy(maxConcurrentProbes = it)) },
            label = stringResource(R.string.profile_concurrency_label),
            error = errors[ProfileSettingsField.MAX_CONCURRENCY],
            modifier = Modifier.fillMaxWidth(),
        )
        NumberField(
            value = state.consecutiveFailures,
            onValueChange = { onStateChange(state.copy(consecutiveFailures = it)) },
            label = stringResource(R.string.profile_failures_label),
            error = errors[ProfileSettingsField.FAILURES],
            modifier = Modifier.fillMaxWidth(),
        )
        NumberField(
            value = state.consecutiveSuccesses,
            onValueChange = { onStateChange(state.copy(consecutiveSuccesses = it)) },
            label = stringResource(R.string.profile_successes_label),
            error = errors[ProfileSettingsField.SUCCESSES],
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.profile_notifications_label),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            val label = stringResource(R.string.profile_notifications_label)
            Switch(
                checked = state.notificationsEnabled,
                onCheckedChange = { onStateChange(state.copy(notificationsEnabled = it)) },
                modifier = Modifier.semantics { contentDescription = label },
            )
        }
        if (state.notificationsEnabled) {
            NumberField(
                value = state.repeatMinutes,
                onValueChange = { onStateChange(state.copy(repeatMinutes = it)) },
                label = stringResource(R.string.profile_repeat_label),
                error = errors[ProfileSettingsField.REPEAT],
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ProfileGroupRows(
    profile: MonitoringProfile,
    isBusy: Boolean,
    onRenameGroup: (String) -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = LinkSondaSpacing.screen)) {
        for (group in profile.groups) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(group.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = pluralStringResource(R.plurals.profile_check_count, group.probeIds.size, group.probeIds.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { onRenameGroup(group.name) }, enabled = !isBusy) {
                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.profile_rename_group))
                }
            }
        }
    }
}

@Composable
private fun ProfileCheckRow(
    probe: ProbeConfig,
    groupName: String,
    enabled: Boolean,
    isBusy: Boolean,
    isPending: Boolean,
    onSetProbeEnabled: ((ProbeId, Boolean) -> Unit)?,
    extended: Boolean,
    onToggleExtended: (() -> Unit)?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    EditorCard {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(probe.name, style = MaterialTheme.typography.bodyLarge)
                val summary = if (isPending) {
                    stringResource(R.string.profile_saving)
                } else {
                    stringResource(
                        R.string.profile_check_detail,
                        stringResource(probe.request.toProtocol().label()),
                        groupName,
                    )
                }
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (extended) {
                    Text(
                        stringResource(R.string.profile_composite_extended_only),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (onSetProbeEnabled != null) {
                val switchLabel = stringResource(R.string.profile_check_enabled_switch, probe.name)
                Switch(
                    checked = enabled,
                    onCheckedChange = { onSetProbeEnabled(probe.id, it) },
                    enabled = !isBusy,
                    modifier = Modifier.semantics { contentDescription = switchLabel },
                )
            }
            Box {
                IconButton(onClick = { menuOpen = true }, enabled = !isBusy) {
                    Icon(
                        Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.profile_check_options, probe.name),
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit)) },
                        onClick = {
                            menuOpen = false
                            onEdit()
                        },
                    )
                    if (onToggleExtended != null) {
                        DropdownMenuItem(
                            text = {
                                Text(stringResource(if (extended) R.string.profile_composite_move_basic else R.string.profile_composite_move_extended))
                            },
                            onClick = {
                                menuOpen = false
                                onToggleExtended()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_delete)) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RenameGroupDialog(
    profile: MonitoringProfile,
    oldName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by rememberSaveable(oldName) { mutableStateOf(oldName) }
    val name = value.trim()
    val duplicate = profile.groups.any { it.name == name && it.name != oldName }
    val invalid = name.isBlank() || duplicate
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.profile_rename_group_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small)) {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(R.string.profile_group_name_label)) },
                    isError = invalid,
                    singleLine = true,
                )
                if (duplicate) {
                    Text(
                        text = stringResource(R.string.profile_group_duplicate),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = !invalid,
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: ProfileSettingsError?,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { { Text(stringResource(it.label())) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
    )
}

@Composable
private fun EditorCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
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
            content()
        }
    }
}

private fun ProfileSettingsError.label(): Int = when (this) {
    ProfileSettingsError.REQUIRED -> R.string.profile_error_required
    ProfileSettingsError.INVALID_INTERVAL -> R.string.profile_error_interval
    ProfileSettingsError.INVALID_CONCURRENCY -> R.string.profile_error_concurrency
    ProfileSettingsError.INVALID_THRESHOLD -> R.string.profile_error_threshold
    ProfileSettingsError.INVALID_REPEAT -> R.string.profile_error_repeat
}
