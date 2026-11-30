package io.github.chuck852.linksonda.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.catalog.BuiltInCatalog
import io.github.chuck852.linksonda.catalog.CatalogTarget
import io.github.chuck852.linksonda.catalog.catalogTargetToProfile
import io.github.chuck852.linksonda.catalog.russiaNetworkTemplate
import io.github.chuck852.linksonda.domain.CompositeRun
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunRecord
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.network.UserHttpsApprovalTarget
import io.github.chuck852.linksonda.network.approvalTargetFromKey
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.execution.ProbeExecutionCoordinator
import io.github.chuck852.linksonda.execution.ProbeExecutionState
import io.github.chuck852.linksonda.ui.execution.ProbeExecutionActions
import io.github.chuck852.linksonda.domain.addOrReplaceProbe
import io.github.chuck852.linksonda.domain.copyMonitoringProfile
import io.github.chuck852.linksonda.domain.newMonitoringProfile
import io.github.chuck852.linksonda.domain.removeProbe
import io.github.chuck852.linksonda.domain.renameGroup
import io.github.chuck852.linksonda.settings.AppSettings
import io.github.chuck852.linksonda.settings.FirstRunProfile
import io.github.chuck852.linksonda.ui.checks.ChecksFilterState
import io.github.chuck852.linksonda.ui.checks.ChecksFilterStateSaver
import io.github.chuck852.linksonda.ui.checks.DEFAULT_GROUP_ID
import io.github.chuck852.linksonda.ui.checks.DEFAULT_GROUP_NAME
import io.github.chuck852.linksonda.ui.checks.ProbeActions
import io.github.chuck852.linksonda.ui.checks.ProbeDraft
import io.github.chuck852.linksonda.ui.checks.ProbeEditorActions
import io.github.chuck852.linksonda.ui.checks.ProbeEditorState
import io.github.chuck852.linksonda.ui.checks.ProbeEditorStatus
import io.github.chuck852.linksonda.ui.checks.ProbeExecutionSnapshot
import io.github.chuck852.linksonda.ui.checks.ProbeProtocol
import io.github.chuck852.linksonda.ui.checks.initialChecksFilters
import io.github.chuck852.linksonda.ui.components.EmptyState
import io.github.chuck852.linksonda.ui.navigation.AppNavigationState
import io.github.chuck852.linksonda.ui.navigation.AppNavigationStateSaver
import io.github.chuck852.linksonda.ui.navigation.AppRoute
import io.github.chuck852.linksonda.ui.navigation.AppTab
import io.github.chuck852.linksonda.ui.navigation.CheckGroupFilter
import io.github.chuck852.linksonda.ui.overview.ManualCheckState
import io.github.chuck852.linksonda.ui.overview.OverviewScreen
import io.github.chuck852.linksonda.ui.overview.CompositeOverviewActions
import io.github.chuck852.linksonda.ui.overview.OverviewUiState
import io.github.chuck852.linksonda.ui.overview.BackgroundMonitoringCard
import io.github.chuck852.linksonda.ui.overview.MonitoringActions
import io.github.chuck852.linksonda.ui.overview.OverviewMonitoring
import io.github.chuck852.linksonda.monitoring.MonitoringPhase
import io.github.chuck852.linksonda.monitoring.MonitoringState
import io.github.chuck852.linksonda.ui.overview.networkUiSummary
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.storage.ProfileStatusHistory
import io.github.chuck852.linksonda.ui.profiles.ProfileEditorScreen
import io.github.chuck852.linksonda.ui.profiles.ProfileListScreen
import io.github.chuck852.linksonda.ui.profiles.toOverviewUiState
import io.github.chuck852.linksonda.ui.report.CompositeReportScreen
import io.github.chuck852.linksonda.ui.screens.ChecksScreen
import io.github.chuck852.linksonda.ui.screens.ApprovedHttpsRequestsSection
import io.github.chuck852.linksonda.ui.screens.HttpsBackgroundApprovalCard
import io.github.chuck852.linksonda.ui.screens.FirstRunScreen
import io.github.chuck852.linksonda.ui.screens.HistoryScreen
import io.github.chuck852.linksonda.ui.screens.ProbeDetailsScreen
import io.github.chuck852.linksonda.ui.screens.ProbeEditorScreen
import io.github.chuck852.linksonda.ui.screens.SettingsScreen
import io.github.chuck852.linksonda.ui.screens.UpdaterActions
import io.github.chuck852.linksonda.updater.UpdaterUiState
import io.github.chuck852.linksonda.ui.theme.ConfirmedAggregateStatus
import io.github.chuck852.linksonda.ui.theme.ConfirmedAggregateStatusSaver
import io.github.chuck852.linksonda.ui.theme.confirm
import io.github.chuck852.linksonda.ui.theme.initialConfirmedAggregateStatus
import java.time.Instant
import kotlinx.coroutines.delay
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import io.github.chuck852.linksonda.ui.theme.LinkSondaTheme
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun LinkSondaApp(
    overviewState: OverviewUiState = OverviewUiState.Empty,
    profiles: List<MonitoringProfile> = emptyList(),
    onSaveProfile: (suspend (MonitoringProfile) -> Boolean)? = null,
    onDeleteProfile: (suspend (ProfileId) -> Boolean)? = null,
    initialNavigation: AppNavigationState = AppNavigationState(),
    editorActions: ProbeEditorActions = ProbeEditorActions(),
    settings: AppSettings = AppSettings.Default,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit = {},
    firstRunProfiles: List<FirstRunProfile> = emptyList(),
    updaterState: UpdaterUiState = UpdaterUiState(),
    updaterActions: UpdaterActions = UpdaterActions(),
    // Authoritative app-scoped state from ProbeExecutionCoordinator. Null means the execution
    // engine is not connected in this build. With an engine, pass its current value (never a
    // transient null) so a run in flight is not mistaken for idle after recreation.
    executionState: ProbeExecutionState? = null,
    executionHistory: Map<ProbeKey, ProbeHistoryState> = emptyMap(),
    recentHistory: Map<ProbeKey, List<ProbeResult>> = emptyMap(),
    executionActions: ProbeExecutionActions = ProbeExecutionActions(),
    onSetProbeEnabled: (suspend (ProfileId, ProbeId, Boolean) -> Boolean)? = null,
    profileStatus: ProfileStatusHistory? = null,
    currentNetwork: NetworkSnapshot? = executionState?.currentNetwork,
    networkKnownOffline: Boolean = false,
    monitoringState: MonitoringState? = null,
    monitoringEligible: Boolean = false,
    monitoringActions: MonitoringActions? = null,
    approvedHttpsKeys: Set<String> = emptySet(),
    httpsApprovalTarget: (ProbeConfig) -> UserHttpsApprovalTarget? = { null },
    onSetHttpsApproval: (suspend (ProfileId, ProbeKey, String, Boolean) -> Boolean)? = null,
    onRevokeHttpsApproval: (suspend (String) -> Boolean)? = null,
    activeCompositeRun: CompositeRunRecord? = null,
    compositeRuns: List<CompositeRun> = emptyList(),
    onStartCompositeRun: ((MonitoringProfile, CompositeRunMode) -> Boolean)? = null,
    onCancelCompositeRun: (() -> Unit)? = null,
) {
    val ungroupedGroupName = stringResource(R.string.profile_group_ungrouped)
    val activeStoredProfile = profiles.firstOrNull { it.id.value == settings.selectedProfileId }
    val activeRun = activeCompositeRun?.takeIf { it.state == CompositeRunState.RUNNING }
    val approvedHttpsProbeIds = remember(activeStoredProfile, approvedHttpsKeys, httpsApprovalTarget) {
        activeStoredProfile?.preset?.probes.orEmpty().mapNotNull { config ->
            config.id.takeIf { httpsApprovalTarget(config)?.targetKey?.let(approvedHttpsKeys::contains) == true }
        }.toSet()
    }
    val now by produceState(initialValue = Instant.now()) {
        while (true) {
            delay(5_000)
            value = Instant.now()
        }
    }
    val currentOverview = remember(
        overviewState,
        activeStoredProfile,
        ungroupedGroupName,
        executionHistory,
        executionState?.running,
        executionState?.manualRunning,
        currentNetwork,
        networkKnownOffline,
        monitoringState?.phase,
        monitoringEligible,
        profileStatus,
        approvedHttpsProbeIds,
        activeRun,
        now,
    ) {
        if (overviewState.isDemo) {
            overviewState
        } else {
            activeStoredProfile?.toOverviewUiState(
                ungroupedGroupName,
                executionHistory,
                executionState?.running ?: emptySet(),
                Instant.now(),
                currentNetwork,
                profileStatus,
                networkKnownOffline,
                executionState?.manualRunningFor(activeStoredProfile.id).orEmpty(),
                approvedHttpsProbeIds,
            )?.let { overview ->
                overview.copy(
                    manualCheck = if (activeRun?.session?.profileId == activeStoredProfile.id) {
                        ManualCheckState.RUNNING
                    } else overview.manualCheck,
                    monitoring = when (monitoringState?.phase) {
                        MonitoringPhase.RUNNING -> OverviewMonitoring.RUNNING
                        MonitoringPhase.PAUSED -> OverviewMonitoring.PAUSED
                        MonitoringPhase.STARTING -> OverviewMonitoring.STARTING
                        MonitoringPhase.STOPPING -> OverviewMonitoring.STOPPING
                        MonitoringPhase.INTERRUPTED -> OverviewMonitoring.INTERRUPTED
                        MonitoringPhase.IDLE, null -> if (monitoringEligible) {
                            OverviewMonitoring.STOPPED
                        } else {
                            OverviewMonitoring.NOT_CONFIGURED
                        }
                    },
                )
            } ?: OverviewUiState.Empty.copy(network = networkUiSummary(currentNetwork, networkKnownOffline))
        }
    }
    val executionRunning = executionState?.running?.isNotEmpty() == true
    val confirmedAggregateStatus = if (currentOverview.isDemo) {
        var confirmed by rememberSaveable(stateSaver = ConfirmedAggregateStatusSaver) {
            mutableStateOf(
                initialConfirmedAggregateStatus(currentOverview.aggregateStatus, executionRunning),
            )
        }
        LaunchedEffect(currentOverview.aggregateStatus, executionRunning) {
            confirmed = confirmed.confirm(currentOverview.aggregateStatus, executionRunning)
        }
        confirmed
    } else {
        ConfirmedAggregateStatus(currentOverview.aggregateStatus)
    }
    LinkSondaTheme(
        confirmedAggregateStatus = confirmedAggregateStatus,
        themeMode = settings.themeMode,
        themeBrightness = settings.themeBrightness,
    ) {
        val activeProfile = currentOverview.activeProfile
        val profileDescription = stringResource(R.string.first_run_profile_details)
        val fallbackProfileDescription = stringResource(R.string.first_run_profile_available_body)
        val availableProfiles = remember(
            firstRunProfiles,
            profiles,
            activeProfile,
            profileDescription,
            fallbackProfileDescription,
        ) {
            when {
                profiles.isNotEmpty() -> profiles.map { profile ->
                    FirstRunProfile(
                        id = profile.id.value,
                        name = profile.name,
                        description = String.format(
                            Locale.US,
                            profileDescription,
                            profile.preset.probes.size,
                            profile.schedule.interval.inWholeSeconds,
                        ),
                    )
                }

                firstRunProfiles.isNotEmpty() -> firstRunProfiles
                else -> listOfNotNull(
                    activeProfile?.let { profile ->
                        FirstRunProfile(
                            id = profile.id,
                            name = profile.name,
                            description = fallbackProfileDescription,
                        )
                    },
                )
            }
        }
        if (!settings.onboardingCompleted) {
            val scope = rememberCoroutineScope()
            val name = stringResource(R.string.profile_composite_russia)
            val description = stringResource(R.string.composite_first_run_description)
            val failure = stringResource(R.string.profile_preset_failed)
            val context = androidx.compose.ui.platform.LocalContext.current
            val template = remember { russiaNetworkTemplate() }
            val showTemplate = onStartCompositeRun != null && onSaveProfile != null &&
                profiles.none { it.template?.id == template.id }
            val choices = if (showTemplate) {
                listOf(FirstRunProfile(COMPOSITE_FIRST_RUN, name, description)) + availableProfiles
            } else availableProfiles
            var saving by remember { mutableStateOf(false) }
            FirstRunScreen(
                profiles = choices,
                onComplete = { profileId, updateChecksEnabled ->
                    val complete: (String?) -> Unit = { selected ->
                        onSettingsChange {
                            it.copy(
                                onboardingCompleted = true,
                                selectedProfileId = selected,
                                updateChecksEnabled = updateChecksEnabled,
                            )
                        }
                    }
                    if (profileId != COMPOSITE_FIRST_RUN) {
                        if (!saving) complete(profileId)
                    } else if (!saving && onSaveProfile != null) {
                        saving = true
                        scope.launch {
                            try {
                                val profile = template.materialize(ProfileId("profile-${UUID.randomUUID()}"), name)
                                if (onSaveProfile(profile)) {
                                    complete(profile.id.value)
                                } else {
                                    android.widget.Toast.makeText(context, failure, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
            )
            return@LinkSondaTheme
        }
        var navigation by rememberSaveable(stateSaver = AppNavigationStateSaver) {
            mutableStateOf(initialNavigation)
        }
        var checksFilters by rememberSaveable(stateSaver = ChecksFilterStateSaver) {
            mutableStateOf(initialChecksFilters(initialNavigation.checksFilter?.groupId))
        }
        val profileEditorStateHolder = rememberSaveableStateHolder()
        val snackbarHostState = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        var shownExecutionErrors by remember { mutableStateOf(emptySet<String>()) }
        val executionBusyMessage = stringResource(R.string.execution_busy)
        LaunchedEffect(executionState?.errors) {
            val errors = executionState?.errors.orEmpty()
            val visible = errors.entries.associate { (key, error) ->
                "$key:$error" to if (error == ProbeExecutionCoordinator.BUSY_ERROR) {
                    executionBusyMessage
                } else {
                    error
                }
            }
            shownExecutionErrors = shownExecutionErrors.intersect(visible.keys)
            val fresh = visible.keys - shownExecutionErrors
            for ((message, keys) in fresh.groupBy { visible.getValue(it) }) {
                shownExecutionErrors += keys
                snackbarHostState.showSnackbar(message)
            }
        }
        var editorBusy by remember { mutableStateOf(false) }
        var profileEditorBusy by remember { mutableStateOf(false) }
        var pendingProbeChange by remember { mutableStateOf<Pair<ProfileId, ProbeId>?>(null) }
        val latestProfiles by rememberUpdatedState(profiles)
        var editorStatus by remember { mutableStateOf<ProbeEditorStatus?>(null) }
        var editorDraft by remember { mutableStateOf<ProbeEditorState?>(null) }
        val demoManualMessage = stringResource(R.string.overview_manual_demo)
        val defaultGroupName = stringResource(R.string.profile_default_group_name)
        val profileDefaultNameTemplate = stringResource(R.string.profile_default_name)
        val profileCopyNameTemplate = stringResource(R.string.profile_copy_name)
        val profileCreatedMessage = stringResource(R.string.profile_created)
        val profileCreateFailedMessage = stringResource(R.string.profile_create_failed)
        val profileCopiedMessage = stringResource(R.string.profile_copied)
        val profileCopyFailedMessage = stringResource(R.string.profile_copy_failed)
        val presetCreatedMessage = stringResource(R.string.profile_preset_created)
        val presetFailedMessage = stringResource(R.string.profile_preset_failed)
        val compositeName = stringResource(R.string.profile_composite_russia)
        val profileActivatedMessage = stringResource(R.string.profile_activated)
        val profileDeletedMessage = stringResource(R.string.profile_deleted)
        val profileDeleteFailedMessage = stringResource(R.string.profile_delete_failed)
        val profileSavedMessage = stringResource(R.string.profile_saved)
        val profileSaveFailedMessage = stringResource(R.string.profile_save_failed)
        val groupRenamedMessage = stringResource(R.string.profile_group_renamed)
        val groupRenameFailedMessage = stringResource(R.string.profile_group_rename_failed)
        val checkDeletedMessage = stringResource(R.string.profile_check_deleted)
        val checkDeleteFailedMessage = stringResource(R.string.profile_check_delete_failed)
        val checkUpdateFailedMessage = stringResource(R.string.profile_check_update_failed)
        val demoActionMessage = stringResource(R.string.action_demo)
        val editorSavedTemplate = stringResource(R.string.editor_saved)
        val runningKeys = executionState?.running ?: emptySet()
        fun startComposite(profile: MonitoringProfile, mode: CompositeRunMode) {
            if (onStartCompositeRun?.invoke(profile, mode) != true) return
            if (navigation.current is AppRoute.CompositeReport) {
                navigation = navigation.back() ?: navigation
            }
            navigation = navigation.openCompositeReport(profile.id.value)
        }
        val onRunManualCheck: (() -> Unit)? = when {
            currentOverview.isDemo && currentOverview.manualCheck == ManualCheckState.IDLE -> {
                {
                    scope.launch {
                        snackbarHostState.showSnackbar(demoManualMessage)
                    }
                }
            }
            activeStoredProfile != null && activeRun == null &&
                currentOverview.manualCheck == ManualCheckState.IDLE -> {
                val profile = activeStoredProfile
                if (onStartCompositeRun != null) {
                    { startComposite(profile, CompositeRunMode.BASIC) }
                } else {
                    executionActions.runManualCheck?.let { run -> { run(profile) } }
                }
            }
            else -> null
        }
        val onCancelManualCheck: (() -> Unit)? =
            if (activeRun != null && activeRun.session.profileId == activeStoredProfile?.id) {
                onCancelCompositeRun
            } else if (!currentOverview.isDemo &&
                activeStoredProfile != null &&
                currentOverview.manualCheck == ManualCheckState.RUNNING &&
                executionActions.cancelManual != null
            ) {
                { executionActions.cancelManual(activeStoredProfile.id) }
            } else {
                null
            }
        LaunchedEffect(navigation.stack) {
            if (navigation.stack.none { it is AppRoute.ProbeEditor }) {
                editorDraft = null
            }
        }
        val probeActions = ProbeActions(
            onRetry = if (currentOverview.isDemo) {
                {
                    scope.launch { snackbarHostState.showSnackbar(demoActionMessage) }
                }
            } else {
                executionActions.retry?.let { retry ->
                    { key ->
                        val item = currentOverview.probes.firstOrNull { it.key == key && it.isEnabled }
                        if (activeStoredProfile != null && item != null) {
                            retry(activeStoredProfile.id, item.config)
                        }
                    }
                }
            },
            onCancel = if (currentOverview.isDemo) null else executionActions.cancel,
            onEdit = { key ->
                editorStatus = null
                editorDraft = null
                navigation = navigation.openProbeEditor(
                    probeId = key.id.value,
                    profileId = activeStoredProfile?.id?.value?.takeUnless { currentOverview.isDemo },
                )
            },
        )
        val openNewEditor: (String?) -> Unit = { profileId ->
            editorStatus = null
            editorDraft = null
            navigation = navigation.openProbeEditor(profileId = profileId)
        }
        val editorRoute = navigation.current as? AppRoute.ProbeEditor
        val editorTargetProfile = when {
            editorRoute == null || currentOverview.isDemo -> null
            editorRoute.profileId == null -> activeStoredProfile
            else -> profiles.firstOrNull { it.id.value == editorRoute.profileId }
        }
        val persistProfile: suspend (MonitoringProfile) -> Boolean = { profile ->
            val save = onSaveProfile
            if (save == null) {
                false
            } else {
                try {
                    save(profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        }
        fun mutateProfile(
            pendingProbe: Pair<ProfileId, ProbeId>? = null,
            mutation: suspend () -> Boolean,
            onComplete: suspend (Boolean) -> Unit,
        ) {
            if (profileEditorBusy || editorBusy) return
            profileEditorBusy = true
            pendingProbeChange = pendingProbe
            scope.launch {
                val saved = try {
                    mutation()
                } finally {
                    pendingProbeChange = null
                    profileEditorBusy = false
                }
                onComplete(saved)
            }
        }
        fun updateProbeEnabled(profileId: ProfileId, probeId: ProbeId, enabled: Boolean) {
            val setEnabled = onSetProbeEnabled ?: return
            mutateProfile(
                pendingProbe = profileId to probeId,
                mutation = {
                    val saved = try {
                        setEnabled(profileId, probeId, enabled)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (saved) {
                        // Profile saves use the emitted profile. Wait for this change before
                        // allowing a save to submit another snapshot.
                        snapshotFlow { latestProfiles.firstOrNull { it.id == profileId } }.first { current ->
                            current == null || current.preset.probes.none { it.id == probeId } ||
                                (probeId !in current.disabledProbeIds) == enabled
                        }
                    }
                    saved
                },
                onComplete = { saved ->
                    if (!saved) snackbarHostState.showSnackbar(checkUpdateFailedMessage)
                },
            )
        }
        val onCreateProfile: () -> Unit = create@{
            if (onSaveProfile == null) return@create
            val profile = newMonitoringProfile(
                id = ProfileId("profile-${UUID.randomUUID()}"),
                name = String.format(
                    Locale.US,
                    profileDefaultNameTemplate,
                    profiles.size + 1,
                ),
            )
            scope.launch {
                val created = persistProfile(profile)
                snackbarHostState.showSnackbar(
                    if (created) profileCreatedMessage else profileCreateFailedMessage,
                )
            }
        }
        val onCopyProfile: (MonitoringProfile) -> Unit = copy@{ source ->
            if (onSaveProfile == null) return@copy
            val copy = copyMonitoringProfile(
                source = source,
                newId = ProfileId("profile-${UUID.randomUUID()}"),
                newName = String.format(Locale.US, profileCopyNameTemplate, source.name),
            )
            scope.launch {
                val copied = persistProfile(copy)
                snackbarHostState.showSnackbar(
                    if (copied) profileCopiedMessage else profileCopyFailedMessage,
                )
            }
        }
        val onCopyBuiltInPreset: (CatalogTarget) -> Unit = preset@{ target ->
            if (onSaveProfile == null || !target.exposed) return@preset
            scope.launch {
                val profile = runCatching {
                    catalogTargetToProfile(
                        target = target,
                        profileId = ProfileId("profile-${UUID.randomUUID()}"),
                    )
                }.getOrNull()
                val copied = profile != null && persistProfile(profile)
                snackbarHostState.showSnackbar(
                    if (copied) presetCreatedMessage else presetFailedMessage,
                )
            }
        }
        val onActivateProfile: (MonitoringProfile) -> Unit = { profile ->
            onSettingsChange { it.copy(selectedProfileId = profile.id.value) }
            scope.launch {
                snackbarHostState.showSnackbar(profileActivatedMessage)
            }
        }
        val onSelectComposite: (() -> Unit)? = onSaveProfile?.let {
            {
                val template = russiaNetworkTemplate()
                val existing = activeStoredProfile?.takeIf { it.template?.id == template.id }
                    ?: profiles.firstOrNull { it.template?.id == template.id }
                val profile = existing ?: template.materialize(
                    ProfileId("profile-${UUID.randomUUID()}"),
                    compositeName,
                )
                mutateProfile(mutation = { existing != null || persistProfile(profile) }) { saved ->
                    if (saved) {
                        onSettingsChange { settings -> settings.copy(selectedProfileId = profile.id.value) }
                        profileEditorStateHolder.removeState(profile.id.value)
                        navigation = navigation.openProfileEditor(profile.id.value)
                    } else {
                        snackbarHostState.showSnackbar(presetFailedMessage)
                    }
                }
            }
        }
        val onDeleteProfileAction: (MonitoringProfile) -> Unit = delete@{ profile ->
            val delete = onDeleteProfile ?: return@delete
            scope.launch {
                val deleted = try {
                    delete(profile.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (deleted && settings.selectedProfileId == profile.id.value) {
                    onSettingsChange { it.copy(selectedProfileId = null) }
                }
                snackbarHostState.showSnackbar(
                    if (deleted) profileDeletedMessage else profileDeleteFailedMessage,
                )
            }
        }
        val onEditorSave: (ProbeDraft) -> Unit = save@{ draft ->
            if (profileEditorBusy || editorBusy) return@save
            val targetProfile = editorTargetProfile
            val profileSaver = onSaveProfile
            if (targetProfile != null && profileSaver != null) {
                scope.launch {
                    editorBusy = true
                    editorStatus = null
                    val saved = try {
                        val updated = targetProfile.addOrReplaceProbe(
                            draft.config, draft.groupName, networkControl = draft.networkControl,
                        )
                        if (!profileSaver(updated)) {
                            null
                        } else {
                            // The profile editor and copy action must see the committed role
                            // before they can write another snapshot of the profile.
                            val committed = snapshotFlow {
                                latestProfiles.firstOrNull { it.id == targetProfile.id }
                            }.first { current ->
                                current == null || (
                                    current.preset.probes.any { it == draft.config } &&
                                        (draft.config.id in current.networkControlProbeIds) == draft.networkControl
                                    )
                            }
                            committed?.preset?.probes?.firstOrNull { it.key == draft.config.key }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    editorBusy = false
                    if (saved == null) {
                        editorStatus = ProbeEditorStatus.SaveFailed
                    } else {
                        editorDraft = null
                        navigation = navigation.back() ?: navigation
                        snackbarHostState.showSnackbar(
                            String.format(Locale.US, editorSavedTemplate, saved.revision.value),
                        )
                    }
                }
                return@save
            }
            val save = editorActions.onSave ?: return@save
            scope.launch {
                editorBusy = true
                editorStatus = null
                val saved = try {
                    save(draft)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                editorBusy = false
                if (saved == null) {
                    editorStatus = ProbeEditorStatus.SaveFailed
                } else {
                    editorDraft = null
                    navigation = navigation.back() ?: navigation
                    snackbarHostState.showSnackbar(
                        String.format(Locale.US, editorSavedTemplate, saved.revision.value),
                    )
                }
            }
        }
        val onEditorTest: (ProbeConfig) -> Unit = test@{ probe ->
            if (editorBusy || profileEditorBusy || probe.id in editorTargetProfile?.disabledProbeIds.orEmpty()) return@test
            val test = executionActions.test?.takeUnless { currentOverview.isDemo }
            val demoTest = editorActions.onTest
            if (test == null && demoTest == null) return@test
            val profileId = editorTargetProfile?.id
            editorBusy = true
            scope.launch {
                editorStatus = ProbeEditorStatus.Running
                val status = try {
                    val result = if (test != null) test(profileId, probe) else demoTest?.invoke(probe)
                    if (result == null) {
                        ProbeEditorStatus.TestDisabled
                    } else {
                        ProbeEditorStatus.TestCompleted(ProbeExecutionSnapshot.of(probe), result)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ProbeEditorStatus.TestFailed
                } finally {
                    editorBusy = false
                }
                if (navigation.stack.lastOrNull { it is AppRoute.ProbeEditor } == editorRoute) {
                    editorStatus = status
                }
            }
        }

        BackHandler(enabled = navigation.canGoBack) {
            navigation.back()?.let { navigation = it }
        }

        val route = navigation.current
        val openProfiles: () -> Unit = { navigation = navigation.selectTab(AppTab.PRESETS) }
        val addActiveCheck: (() -> Unit)? = activeStoredProfile?.let { profile ->
            { openNewEditor(profile.id.value) }
        }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                AppTopBar(
                    title = route.title(),
                    canNavigateBack = navigation.canGoBack,
                    showSettings = route != AppRoute.Settings,
                    onBack = { navigation.back()?.let { navigation = it } },
                    onSettings = { navigation = navigation.openSettings() },
                )
            },
            bottomBar = {
                AppBottomBar(
                    selectedTab = navigation.selectedTab,
                    onSelectTab = { tab ->
                        navigation = navigation.selectTab(tab)
                        if (tab == AppTab.CHECKS) {
                            checksFilters = checksFilters.copy(groupId = null)
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                when (route) {
                    is AppRoute.Tab -> when (route.tab) {
                        AppTab.OVERVIEW -> OverviewScreen(
                            state = currentOverview,
                            onGroupClick = { group ->
                                checksFilters = ChecksFilterState(groupId = group.id)
                                navigation = navigation.openChecks(CheckGroupFilter(group.id))
                            },
                            onRunManualCheck = onRunManualCheck,
                            onCancelManualCheck = onCancelManualCheck,
                            onOpenProfiles = openProfiles,
                            onProbeClick = { navigation = navigation.openProbeDetails(it.id.value) },
                            reportContent = activeStoredProfile?.let { profile ->
                                val latest = compositeRuns.firstOrNull { it.record.session.profileId == profile.id }
                                val extended = onStartCompositeRun != null && activeRun == null &&
                                    currentOverview.manualCheck == ManualCheckState.IDLE &&
                                    profile.extendedProbeIds.any { it !in profile.disabledProbeIds }
                                if (latest != null || extended) {
                                    {
                                        CompositeOverviewActions(
                                            onOpenLatest = latest?.let { run ->
                                                { navigation = navigation.openCompositeReport(profile.id.value, run.record.session.id) }
                                            },
                                            onRunExtended = if (extended) {
                                                { startComposite(profile, CompositeRunMode.EXTENDED) }
                                            } else null,
                                        )
                                    }
                                } else null
                            },
                            monitoringContent = if (monitoringState != null && monitoringActions != null) {
                                {
                                    BackgroundMonitoringCard(
                                        monitoringState, activeStoredProfile != null, monitoringEligible, monitoringActions,
                                    )
                                }
                            } else null,
                        )

                        AppTab.CHECKS -> ChecksScreen(
                            state = currentOverview,
                            filters = checksFilters,
                            onFiltersChange = { checksFilters = it },
                            onProbeClick = { navigation = navigation.openProbeDetails(it.id.value) },
                            onAddCheck = addActiveCheck,
                            onOpenProfiles = openProfiles,
                        )

                        AppTab.PRESETS -> ProfileListScreen(
                            profiles = profiles,
                            activeProfileId = settings.selectedProfileId,
                            onCreate = onCreateProfile,
                            onActivate = onActivateProfile,
                            onEdit = { profile ->
                                profileEditorStateHolder.removeState(profile.id.value)
                                navigation = navigation.openProfileEditor(profile.id.value)
                            },
                            onCopy = onCopyProfile,
                            onDelete = onDeleteProfileAction,
                            builtInPresets = BuiltInCatalog.exposedTargets,
                            onCopyPreset = onCopyBuiltInPreset,
                            onSelectComposite = onSelectComposite,
                        )

                        AppTab.HISTORY -> HistoryScreen(runs = compositeRuns) { run ->
                            navigation = navigation.openCompositeReport(
                                run.record.session.profileId.value,
                                run.record.session.id,
                            )
                        }
                    }

                    is AppRoute.CompositeReport -> {
                        val pending = activeRun?.takeIf {
                            it.session.profileId.value == route.profileId &&
                                (route.sessionId == null || it.session.id == route.sessionId)
                        }
                        val profileRuns = compositeRuns.filter { it.record.session.profileId.value == route.profileId }
                        val saved = profileRuns.firstOrNull { candidate ->
                            val id = pending?.session?.id ?: route.sessionId
                            id == null || id == candidate.record.session.id
                        }
                        val run = if (pending != null) CompositeRun(pending, saved?.results.orEmpty()) else saved
                        if (run == null) {
                            Box(Modifier.fillMaxSize().padding(LinkSondaSpacing.screen)) {
                                Text(stringResource(R.string.composite_report_unavailable))
                            }
                        } else {
                            val profile = profiles.firstOrNull { it.id == run.record.session.profileId }
                            CompositeReportScreen(
                                run = run,
                                history = profileRuns,
                                now = maxOf(now, Instant.now()),
                                onRepeat = profile?.takeIf { activeRun == null && onStartCompositeRun != null }?.let {
                                    { startComposite(it, run.record.plan.mode) }
                                },
                                onCancel = if (pending != null) onCancelCompositeRun else null,
                            )
                        }
                    }

                    is AppRoute.FilteredChecks -> ChecksScreen(
                        state = currentOverview,
                        filters = checksFilters,
                        onFiltersChange = { checksFilters = it },
                        onProbeClick = { navigation = navigation.openProbeDetails(it.id.value) },
                        onAddCheck = addActiveCheck,
                        onOpenProfiles = openProfiles,
                    )

                    is AppRoute.ProbeDetails -> {
                        val item = currentOverview.probe(ProbeId(route.probeId))
                        val target = item?.config?.let(httpsApprovalTarget)
                        ProbeDetailsScreen(
                            item = item,
                            actions = probeActions,
                            isDemo = currentOverview.isDemo,
                            history = item?.let { recentHistory[it.key] } ?: emptyList(),
                            assessRequest = editorActions.assess,
                            isRunning = item?.key?.let { it in runningKeys } == true,
                            backgroundApprovalContent = if (item != null && target != null && activeStoredProfile != null &&
                                onSetHttpsApproval != null
                            ) {
                                {
                                    HttpsBackgroundApprovalCard(target, target.targetKey in approvedHttpsKeys) { approved ->
                                        onSetHttpsApproval(activeStoredProfile.id, item.key, target.targetKey, approved)
                                    }
                                }
                            } else null,
                        )
                    }

                    is AppRoute.ProbeEditor -> {
                        val targetProfile = editorTargetProfile
                        val editorOverview = targetProfile?.toOverviewUiState(
                            ungroupedGroupName,
                            network = currentNetwork,
                            networkKnownOffline = networkKnownOffline,
                        ) ?: currentOverview
                        val item = route.probeId?.let { editorOverview.probe(ProbeId(it)) }
                        if (route.profileId != null && targetProfile == null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(LinkSondaSpacing.screen),
                            ) {
                                EmptyState(
                                    title = R.string.profile_not_found_title,
                                    body = R.string.profile_not_found_body,
                                )
                            }
                        } else if (route.probeId != null && item == null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(LinkSondaSpacing.screen),
                            ) {
                                EmptyState(
                                    title = R.string.editor_not_found_title,
                                    body = R.string.editor_not_found_body,
                                )
                            }
                        } else {
                            val defaultGroup = editorOverview.groups.firstOrNull {
                                it.id == checksFilters.groupId
                            } ?: editorOverview.groups.firstOrNull()
                            val newProbeId = remember(route.probeId, route.initialProtocol) {
                                "probe-${UUID.randomUUID()}"
                            }
                            val builtState = remember(
                                route.probeId,
                                route.initialProtocol,
                                item?.key,
                                item?.isNetworkControl,
                                defaultGroup?.id,
                            ) {
                                if (item != null) {
                                    ProbeEditorState.from(
                                        item.config, item.groupId, item.groupName, item.isNetworkControl,
                                    )
                                } else {
                                    ProbeEditorState.forNew(
                                        probeId = newProbeId,
                                        groupId = defaultGroup?.id ?: DEFAULT_GROUP_ID,
                                        groupName = defaultGroup?.name ?: defaultGroupName,
                                        protocol = route.initialProtocol
                                            ?.let { name -> ProbeProtocol.entries.firstOrNull { it.name == name } }
                                            ?: ProbeProtocol.HTTPS,
                                    )
                                }
                            }
                            ProbeEditorScreen(
                                initialState = editorDraft ?: builtState,
                                baseConfig = item?.config,
                                isDemo = currentOverview.isDemo,
                                isBusy = editorBusy || profileEditorBusy,
                                canSave = editorActions.onSave != null ||
                                    (onSaveProfile != null && targetProfile != null),
                                canTest = executionActions.test != null || editorActions.onTest != null,
                                status = editorStatus,
                                onSave = onEditorSave,
                                onTest = onEditorTest,
                                onDraftChange = { editorDraft = it },
                                isProbeDisabled = item?.isEnabled == false,
                                assess = editorActions.assess,
                                approvedHttpsKeys = approvedHttpsKeys,
                            )
                        }
                    }

                    is AppRoute.ProfileEditor -> {
                        val profile = profiles.firstOrNull { it.id.value == route.profileId }
                        if (profile == null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(LinkSondaSpacing.screen),
                            ) {
                                EmptyState(
                                    title = R.string.profile_not_found_title,
                                    body = R.string.profile_not_found_body,
                                )
                            }
                        } else {
                            profileEditorStateHolder.SaveableStateProvider(profile.id.value) {
                                ProfileEditorScreen(
                                    profile = profile,
                                    isBusy = profileEditorBusy || editorBusy,
                                    canSave = onSaveProfile != null,
                                    onSave = { updated ->
                                        mutateProfile(mutation = { persistProfile(updated) }) { saved ->
                                            if (saved && navigation.current == route) {
                                                navigation = navigation.back() ?: navigation
                                            }
                                            snackbarHostState.showSnackbar(
                                                if (saved) profileSavedMessage else profileSaveFailedMessage,
                                            )
                                        }
                                    },
                                    onRenameGroup = { oldName, newName ->
                                        mutateProfile(
                                            mutation = {
                                                val updated = try {
                                                    profile.renameGroup(oldName, newName)
                                                } catch (_: IllegalArgumentException) {
                                                    null
                                                }
                                                updated != null && persistProfile(updated)
                                            },
                                            onComplete = { saved ->
                                                snackbarHostState.showSnackbar(
                                                    if (saved) groupRenamedMessage else groupRenameFailedMessage,
                                                )
                                            },
                                        )
                                    },
                                    onEditCheck = { probe ->
                                        editorStatus = null
                                        editorDraft = null
                                        navigation = navigation.openProbeEditor(
                                            probeId = probe.id.value,
                                            profileId = profile.id.value,
                                        )
                                    },
                                    onDeleteCheck = { probe ->
                                        mutateProfile(mutation = { persistProfile(profile.removeProbe(probe.id)) }) { saved ->
                                            snackbarHostState.showSnackbar(
                                                if (saved) checkDeletedMessage else checkDeleteFailedMessage,
                                            )
                                        }
                                    },
                                    onAddCheck = { openNewEditor(profile.id.value) },
                                    onApplyTemplate = if (onSaveProfile == null) null else { updated ->
                                        mutateProfile(mutation = { persistProfile(updated) }) { saved ->
                                            snackbarHostState.showSnackbar(
                                                if (saved) profileSavedMessage else profileSaveFailedMessage,
                                            )
                                        }
                                    },
                                    onSetProbeExtended = if (onSaveProfile == null) null else { probeId, extended ->
                                        val updated = profile.copy(
                                            extendedProbeIds = if (extended) {
                                                profile.extendedProbeIds + probeId
                                            } else profile.extendedProbeIds - probeId,
                                        )
                                        mutateProfile(mutation = {
                                            if (!persistProfile(updated)) false
                                            else {
                                                snapshotFlow {
                                                    latestProfiles.firstOrNull { it.id == profile.id }
                                                }.first { current ->
                                                    current == null || (probeId in current.extendedProbeIds) == extended
                                                }
                                                true
                                            }
                                        }) { saved ->
                                            if (!saved) snackbarHostState.showSnackbar(checkUpdateFailedMessage)
                                        }
                                    },
                                    pendingProbeId = pendingProbeChange?.takeIf { it.first == profile.id }?.second,
                                    onSetProbeEnabled = if (onSetProbeEnabled == null) {
                                        null
                                    } else {
                                        { probeId, enabled -> updateProbeEnabled(profile.id, probeId, enabled) }
                                    },
                                )
                            }
                        }
                    }

                    AppRoute.Settings -> SettingsScreen(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        updaterState = updaterState,
                        updaterActions = updaterActions,
                        backgroundApprovalContent = onRevokeHttpsApproval?.let { revoke ->
                            {
                                val targets = remember(approvedHttpsKeys) {
                                    approvedHttpsKeys.sorted().mapNotNull(::approvalTargetFromKey)
                                }
                                ApprovedHttpsRequestsSection(targets, revoke)
                            }
                        },
                    )
                }
            }
        }
    }
}

private const val COMPOSITE_FIRST_RUN = "built-in:composite"

@Composable
private fun AppTopBar(
    title: String,
    canNavigateBack: Boolean,
    showSettings: Boolean,
    onBack: () -> Unit,
    onSettings: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
                .heightIn(min = 64.dp)
                .padding(horizontal = LinkSondaSpacing.extraSmall, vertical = LinkSondaSpacing.extraSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canNavigateBack) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                    )
                }
            }
            Text(
                text = title,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = LinkSondaSpacing.medium)
                    .semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (showSettings) {
                IconButton(onClick = onSettings) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = stringResource(R.string.top_bar_settings),
                    )
                }
            }
        }
    }
}

@Composable
private fun AppBottomBar(
    selectedTab: AppTab,
    onSelectTab: (AppTab) -> Unit,
) {
    val showLabels = LocalDensity.current.fontScale < 1.5f
    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        for (tab in AppTab.entries) {
            val label = stringResource(tab.label())
            NavigationBarItem(
                selected = selectedTab == tab,
                onClick = { onSelectTab(tab) },
                modifier = if (showLabels) {
                    Modifier
                } else {
                    Modifier.semantics { contentDescription = label }
                },
                icon = {
                    Icon(
                        imageVector = tab.icon(),
                        contentDescription = null,
                    )
                },
                label = if (showLabels) {
                    { Text(label) }
                } else {
                    null
                },
            )
        }
    }
}

@Composable
private fun AppRoute.title(): String = when (this) {
    is AppRoute.Tab -> stringResource(tab.label())
    is AppRoute.FilteredChecks -> stringResource(R.string.nav_checks)
    is AppRoute.ProbeDetails -> stringResource(R.string.probe_details_title)
    is AppRoute.ProbeEditor -> if (probeId == null) {
        stringResource(R.string.editor_title_new)
    } else {
        stringResource(R.string.editor_title_edit)
    }

    is AppRoute.ProfileEditor -> stringResource(R.string.profile_editor_title)
    is AppRoute.CompositeReport -> stringResource(
        if (LocalDensity.current.fontScale >= 1.5f) {
            R.string.composite_report_short_title
        } else {
            R.string.composite_report_title
        },
    )
    AppRoute.Settings -> stringResource(R.string.top_bar_settings)
}

private fun AppTab.label(): Int = when (this) {
    AppTab.OVERVIEW -> R.string.nav_overview
    AppTab.CHECKS -> R.string.nav_checks
    AppTab.PRESETS -> R.string.nav_presets
    AppTab.HISTORY -> R.string.nav_history
}

private fun AppTab.icon(): ImageVector = when (this) {
    AppTab.OVERVIEW -> Icons.Rounded.Home
    AppTab.CHECKS -> Icons.AutoMirrored.Rounded.List
    AppTab.PRESETS -> Icons.Rounded.Star
    AppTab.HISTORY -> Icons.Rounded.DateRange
}
