package io.github.chuck852.linksonda

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import io.github.chuck852.linksonda.catalog.compositeMissingGroups
import io.github.chuck852.linksonda.catalog.compositeServiceDependencies
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.settings.AppLanguage
import io.github.chuck852.linksonda.settings.SettingsStore
import io.github.chuck852.linksonda.settings.applySystemAppLanguage
import io.github.chuck852.linksonda.settings.withAppLanguage
import io.github.chuck852.linksonda.ui.LinkSondaApp
import io.github.chuck852.linksonda.ui.checks.ProbeEditorActions
import io.github.chuck852.linksonda.ui.checks.ProbeTestOutcome
import io.github.chuck852.linksonda.ui.execution.ProbeExecutionActions
import io.github.chuck852.linksonda.ui.execution.ProbeExecutionViewModel
import io.github.chuck852.linksonda.ui.overview.MonitoringActions
import io.github.chuck852.linksonda.ui.screens.UpdaterActions
import io.github.chuck852.linksonda.updater.UpdaterScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var settingsStore: SettingsStore

    override fun onResume() {
        super.onResume()
        (application as LinkSondaApplication).monitoring.refreshNotificationVisibility()
    }

    private val executionViewModel: ProbeExecutionViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ProbeExecutionViewModel(
                    (application as LinkSondaApplication).probeExecutionCoordinator,
                ) as T
        }
    }

    override fun attachBaseContext(newBase: Context) {
        settingsStore = (newBase.applicationContext as LinkSondaApplication).settingsStore
        super.attachBaseContext(newBase.withAppLanguage(settingsStore.current().language))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startupLanguage = settingsStore.current().language
        val startupRetentionDays = settingsStore.current().historyRetentionDays
        if (startupLanguage != AppLanguage.SYSTEM) {
            // SYSTEM is left to the platform picker; an explicit choice is restored here.
            applySystemAppLanguage(startupLanguage)
        }
        // The startup snapshot can be stale after process death; DataStore wins once it is read.
        lifecycleScope.launch {
            try {
                settingsStore.initialize()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not load authoritative settings", error)
                return@launch
            }
            val loadedLanguage = settingsStore.current().language
            UpdaterScheduler.sync(this@MainActivity, settingsStore.current().updateChecksEnabled)
            try {
                // Keep the larger of the startup snapshot and the authoritative value: if
                // DataStore is unreadable, pruning with the default must not delete history the
                // last good settings allowed to keep.
                val retentionDays = maxOf(
                    startupRetentionDays,
                    settingsStore.current().historyRetentionDays,
                )
                (application as LinkSondaApplication).pruneHistoryOnce(retentionDays)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not prune history", error)
            }
            if (loadedLanguage != startupLanguage) {
                applySystemAppLanguage(loadedLanguage)
                recreate()
            }
        }
        enableEdgeToEdge()
        val application = application as LinkSondaApplication
        setContent {
            val settings by settingsStore.settings.collectAsState()
            val storedProfiles by application.profiles.collectAsState()
            val profiles = remember(storedProfiles) { storedProfiles.map { it.definition } }
            val updaterState by application.updater.state.collectAsState()
            val executionState by executionViewModel.state.collectAsState()
            val activeCompositeRun by application.compositeRunExecutor.active.collectAsState()
            val compositeRuns by remember(application) { application.compositeRunRepository.observeRecent() }
                .collectAsState(initial = emptyList())
            val activeNetworkContext by application.activeNetworkContext.collectAsState()
            val statusNetwork by application.statusNetwork.collectAsState()
            val profileStatus by application.profileStatus.collectAsState()
            val monitoringState by application.monitoring.state.collectAsState()
            val approvedHttpsKeys by application.userHttpsApprovals.approvedKeys.collectAsState()
            val activeStoredProfile = remember(storedProfiles, settings.selectedProfileId) {
                storedProfiles.firstOrNull { it.definition.id.value == settings.selectedProfileId }
            }
            val activeProfile = activeStoredProfile?.definition
            val monitoringEligible = remember(activeProfile, approvedHttpsKeys) {
                activeProfile?.let { application.hasMonitoringTargets(it, approvedHttpsKeys) } == true
            }
            val currentStatus = remember(profileStatus, activeStoredProfile, statusNetwork) {
                profileStatus?.takeIf { it.sessionId == statusNetwork?.id }
                    ?.let { status -> activeStoredProfile?.let(status::forProfile) }
            }
            val executionHistory by produceState(
                initialValue = emptyMap<ProbeKey, ProbeHistoryState>(),
                activeProfile?.id,
                activeProfile?.preset,
            ) {
                val profile = activeProfile
                if (profile == null) {
                    value = emptyMap()
                    return@produceState
                }
                executionViewModel.observeState(profile.preset.probes.map { it.key }.toSet())
                    .collect { value = it }
            }
            val recentHistory by produceState(
                initialValue = emptyMap<ProbeKey, List<ProbeResult>>(),
                activeProfile?.id,
                activeProfile?.preset,
            ) {
                val profile = activeProfile
                if (profile == null) {
                    value = emptyMap()
                    return@produceState
                }
                val flows = profile.preset.probes.map { config ->
                    executionViewModel.observeRecent(config.key, RECENT_HISTORY_LIMIT)
                        .map { results -> config.key to results }
                }
                if (flows.isEmpty()) {
                    value = emptyMap()
                } else {
                    combine(flows) { results -> results.toMap() }.collect { value = it }
                }
            }
            val executionActions = remember(executionViewModel) {
                ProbeExecutionActions(
                    runManualCheck = { profile ->
                        executionViewModel.run(profile, ProbeMode.MANUAL)
                    },
                    retry = { profileId, config ->
                        executionViewModel.retry(profileId, config, ProbeMode.MANUAL)
                    },
                    cancel = executionViewModel::cancel,
                    cancelManual = executionViewModel::cancelManual,
                    test = { profileId, config ->
                        executionViewModel.test(profileId, config)?.let { outcome ->
                            ProbeTestOutcome(
                                result = outcome.result,
                                network = outcome.network,
                                elapsed = (outcome.result as? ProbeResult.Completed)?.timing?.elapsed,
                                isDemo = false,
                            )
                        }
                    },
                )
            }
            val scope = rememberCoroutineScope()
            LinkSondaApp(
                settings = settings,
                profiles = profiles,
                executionState = executionState,
                activeCompositeRun = activeCompositeRun,
                compositeRuns = compositeRuns,
                onStartCompositeRun = { profile, mode ->
                    application.compositeRunExecutor.start(
                        profile,
                        mode,
                        services = compositeServiceDependencies(profile),
                        missingGroups = compositeMissingGroups(profile, mode),
                    )
                },
                onCancelCompositeRun = application.compositeRunExecutor::cancel,
                currentNetwork = activeNetworkContext.snapshot,
                networkKnownOffline = activeNetworkContext.knownOffline,
                monitoringState = monitoringState,
                monitoringEligible = monitoringEligible,
                approvedHttpsKeys = approvedHttpsKeys,
                httpsApprovalTarget = application.userHttpsApprovals::candidate,
                onSetHttpsApproval = application::setSavedHttpsApproval,
                onRevokeHttpsApproval = { application.userHttpsApprovals.update(it, false) },
                monitoringActions = MonitoringActions(
                    start = activeProfile?.let { profile ->
                        { scope.launch { application.monitoring.start(profile.id) } }
                    },
                    pause = application.monitoring::pause,
                    resume = application.monitoring::resume,
                    stop = application.monitoring::stop,
                ),
                executionHistory = executionHistory,
                profileStatus = currentStatus,
                recentHistory = recentHistory,
                executionActions = executionActions,
                editorActions = remember(application) { ProbeEditorActions(assess = application::assessProbe) },
                onSetProbeEnabled = application.profileRepository::setProbeEnabled,
                onSaveProfile = { profile ->
                    try {
                        application.profileRepository.saveProfile(profile)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                },
                onDeleteProfile = { profileId ->
                    try {
                        application.profileRepository.deleteProfile(profileId)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                },
                updaterState = updaterState,
                updaterActions = UpdaterActions(
                    checkNow = application.updater::checkNow,
                    download = application.updater::download,
                    cancelDownload = application.updater::cancelDownload,
                    install = application.updater::install,
                    openInstallPermission = ::openInstallPermission,
                ),
                onSettingsChange = { transform ->
                    scope.launch {
                        val update = try {
                            settingsStore.update(transform)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        if (update == null) {
                            Toast.makeText(
                                this@MainActivity,
                                R.string.settings_save_failed,
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else if (update.previous.language != update.current.language) {
                            applySystemAppLanguage(update.current.language)
                            recreate()
                        } else if (update.previous.updateChecksEnabled != update.current.updateChecksEnabled) {
                            UpdaterScheduler.sync(
                                this@MainActivity,
                                update.current.updateChecksEnabled,
                            )
                        }
                    }
                },
            )
        }
    }

    private fun openInstallPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ),
            )
        }
    }

    private companion object {
        const val TAG = "LinkSondaSettings"
        const val RECENT_HISTORY_LIMIT = 50
    }
}
