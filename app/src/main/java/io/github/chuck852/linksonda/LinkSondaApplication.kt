package io.github.chuck852.linksonda

import android.app.Application
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import androidx.room.Room
import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.catalog.CatalogExecutionSource
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.diagnosticVersion
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.monitoring.MonitoringController
import io.github.chuck852.linksonda.monitoring.MonitoringNetwork
import io.github.chuck852.linksonda.monitoring.MonitoringScheduler
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeHistoryRepository
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeRunner
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.execution.CompositeRunExecutor
import io.github.chuck852.linksonda.execution.ProbeExecutionCoordinator
import io.github.chuck852.linksonda.network.AdmissionController
import io.github.chuck852.linksonda.network.AdmissionPolicy
import io.github.chuck852.linksonda.network.monitoringFixtureIdentity
import io.github.chuck852.linksonda.network.monitoringFixtureLimits
import io.github.chuck852.linksonda.network.AndroidNetworkSnapshotProvider
import io.github.chuck852.linksonda.network.CatalogProbeEndpointResolver
import io.github.chuck852.linksonda.network.DnsProbeRunner
import io.github.chuck852.linksonda.network.FileAdmissionStore
import io.github.chuck852.linksonda.network.HttpProbeRunner
import io.github.chuck852.linksonda.network.IcmpProbeRunner
import io.github.chuck852.linksonda.network.ProbeExecutionService
import io.github.chuck852.linksonda.network.ProbeLocalNetworkAccess
import io.github.chuck852.linksonda.network.ProbeRunnerRegistry
import io.github.chuck852.linksonda.network.UserHttpsApprovals
import io.github.chuck852.linksonda.network.SecureDnsProbeRunner
import io.github.chuck852.linksonda.network.SocketProbeRunner
import io.github.chuck852.linksonda.settings.DataStoreSettingsStorage
import io.github.chuck852.linksonda.settings.PersistentSettingsStore
import io.github.chuck852.linksonda.settings.SettingsStore
import io.github.chuck852.linksonda.storage.HistoryMaintenance
import io.github.chuck852.linksonda.storage.LinkSondaDatabase
import io.github.chuck852.linksonda.storage.RoomCompositeRunRepository
import io.github.chuck852.linksonda.storage.RoomProfileRepository
import io.github.chuck852.linksonda.storage.RoomProbeHistoryRepository
import io.github.chuck852.linksonda.storage.RoomResultRepository
import io.github.chuck852.linksonda.ui.checks.ProbeEditorAdmission
import io.github.chuck852.linksonda.ui.checks.ProbeEditorAvailability
import io.github.chuck852.linksonda.updater.GITHUB_RELEASES_URL
import io.github.chuck852.linksonda.updater.Updater
import java.io.File
import java.time.Clock
import java.util.UUID
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owns the process-wide stores so every Activity reads and writes the same state. */
class LinkSondaApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsStore: SettingsStore by lazy {
        PersistentSettingsStore(DataStoreSettingsStorage(this))
    }

    val database: LinkSondaDatabase by lazy {
        Room.databaseBuilder(this, LinkSondaDatabase::class.java, DATABASE_NAME)
            .addMigrations(
                LinkSondaDatabase.MIGRATION_1_2,
                LinkSondaDatabase.MIGRATION_2_3,
                LinkSondaDatabase.MIGRATION_3_4,
                LinkSondaDatabase.MIGRATION_4_5,
                LinkSondaDatabase.MIGRATION_5_6,
            )
            .build()
    }

    val profileRepository by lazy { RoomProfileRepository(database) }
    internal val userHttpsApprovals by lazy { UserHttpsApprovals(this) }
    internal val profiles by lazy {
        profileRepository.observeStoredProfiles().stateIn(applicationScope, SharingStarted.Eagerly, emptyList())
    }
    val resultRepository by lazy { RoomResultRepository(database, measurementPoint) }
    internal val compositeRunRepository by lazy { RoomCompositeRunRepository(database) }
    val historyMaintenance by lazy { HistoryMaintenance(database) }
    val probeHistoryRepository: ProbeHistoryRepository by lazy {
        RoomProbeHistoryRepository(database, measurementPoint)
    }

    private val networkSnapshotProvider by lazy { AndroidNetworkSnapshotProvider(this) }
    internal val statusNetwork get() = networkSnapshotProvider.statusSession
    internal val activeNetworkContext get() = networkSnapshotProvider.activeContext

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val profileStatus by lazy {
        combine(
            settingsStore.settings.map { it.selectedProfileId }.distinctUntilChanged(),
            statusNetwork,
        ) { profileId, session -> profileId to session }
            .flatMapLatest { (profileId, session) ->
                if (profileId == null || session == null) flowOf(null)
                else resultRepository.observeStatus(ProfileId(profileId), session.id, session.networkId)
            }.stateIn(applicationScope, SharingStarted.Eagerly, null)
    }

    private val admissionController by lazy {
        val policy = AdmissionPolicy()
        AdmissionController(
            store = FileAdmissionStore(File(filesDir, ADMISSION_FILE_NAME)),
            policyIndex = executionCatalog,
            policy = policy,
            effectiveLimits = { identity -> monitoringFixtureLimits(identity, policy.limitsFor(identity)) },
            userHttpsApproved = userHttpsApprovals::allows,
        )
    }

    private val executionCatalog = object : CatalogExecutionSource by BuiltInCatalogExecutionSource {
        override fun policyFor(attempt: ProbeAttempt) =
            monitoringFixtureIdentity(attempt) ?: BuiltInCatalogExecutionSource.policyFor(attempt)

        override fun resolve(attempt: ProbeAttempt) = policyFor(attempt)
    }
    private val endpointResolver = CatalogProbeEndpointResolver(executionCatalog)

    internal suspend fun assessProbe(config: ProbeConfig): ProbeEditorAvailability = withContext(Dispatchers.IO) {
        suspend fun assess(mode: ProbeMode): ProbeEditorAdmission {
            val assessment = admissionController.assess(config, mode, endpointResolver)
            return ProbeEditorAdmission(
                assessment.decision,
                assessment.effectiveInterval,
                assessment.operationQualified,
            )
        }
        ProbeEditorAvailability(
            manual = assess(ProbeMode.MANUAL),
            background = assess(ProbeMode.BACKGROUND),
            blockReason = probeExecutionService.knownExecutionBlock(config),
        )
    }

    private fun isBackgroundApproved(config: ProbeConfig, approvedKeys: Set<String>): Boolean = runCatching {
        val endpoint = endpointResolver.resolve(config)
        when (endpoint.identity.approval) {
            ProbeEndpointApproval.BACKGROUND_APPROVED -> endpoint.targetKey in endpoint.identity.allowedTargets
            ProbeEndpointApproval.MANUAL_ONLY ->
                userHttpsApprovals.candidate(config)?.targetKey in approvedKeys
            else -> false
        }
    }.getOrDefault(false)

    internal fun hasMonitoringTargets(profile: MonitoringProfile, approvedKeys: Set<String>): Boolean =
        profile.preset.probes.any { it.id !in profile.disabledProbeIds && isBackgroundApproved(it, approvedKeys) }

    internal suspend fun setSavedHttpsApproval(
        profileId: ProfileId,
        probe: ProbeKey,
        targetKey: String,
        approved: Boolean,
    ): Boolean {
        val current = profileRepository.readProfile(profileId)?.preset?.probes?.firstOrNull { it.key == probe }
            ?: return false
        if (userHttpsApprovals.candidate(current)?.targetKey != targetKey) return false
        return userHttpsApprovals.update(targetKey, approved)
    }

    private val measurementPoint by lazy {
        val preferences = getSharedPreferences("diagnostic-point", MODE_PRIVATE)
        val id = preferences.getString("id", null) ?: UUID.randomUUID().toString().also { generated ->
            preferences.edit(commit = true) { putString("id", generated) }
        }
        MeasurementPoint(MeasurementOrigin.ANDROID, id)
    }

    private val localNetworkAccess by lazy { ProbeLocalNetworkAccess.android(this) }
    private val runnerRegistry by lazy { productionRunnerRegistry(localNetworkAccess) }

    /** The only production execution entry point; the admission controller stays private. */
    private val probeExecutionService by lazy {
        ProbeExecutionService(
            registry = runnerRegistry,
            captureNetwork = networkSnapshotProvider::captureSession,
            resolver = endpointResolver,
            gate = admissionController,
            clock = Clock.systemUTC(),
            localAccess = localNetworkAccess,
        )
    }
    val probeExecutionGateway: ProbeExecutionGateway get() = probeExecutionService

    private fun openDiagnosticSession(profile: MonitoringProfile, expectedNetwork: String? = null): DiagnosticSession? =
        probeExecutionService.openDiagnosticSession(profile, measurementPoint, executionCatalog.catalogVersion, expectedNetwork)

    internal val compositeRunExecutor by lazy {
        CompositeRunExecutor(
            scope = applicationScope,
            store = compositeRunRepository,
            openSession = { profile -> checkNotNull(openDiagnosticSession(profile)) },
            executeProbe = { profileId, config, session ->
                probeExecutionCoordinator.runCompositeStep(profileId, config) {
                    val outcome = probeExecutionService.executeDiagnostic(config, ProbeMode.MANUAL, session) {
                        saveCompositeObservation(it)
                    }
                    withContext(NonCancellable) { saveCompositeObservation(outcome) }
                }
            },
        )
    }

    private suspend fun saveCompositeObservation(outcome: ProbeExecutionOutcome): ProbeResult {
        val result = when (val raw = outcome.result) {
            is ProbeResult.Completed -> raw.copy(networkAtRun = outcome.network, executionMode = ProbeMode.MANUAL)
            is ProbeResult.Skipped -> raw.copy(networkAtRun = outcome.network, executionMode = ProbeMode.MANUAL)
        }
        resultRepository.saveResult(result, outcome.network)
        return result
    }

    val probeExecutionCoordinator: ProbeExecutionCoordinator by lazy {
        ProbeExecutionCoordinator(
            gateway = probeExecutionGateway,
            results = resultRepository,
            history = probeHistoryRepository,
            network = networkSnapshotProvider,
            scope = applicationScope,
            probeEnabled = profileRepository::probeEnabled,
            openDiagnosticSession = { profile -> openDiagnosticSession(profile) },
            executeDiagnostic = stored@{ profileId, config, mode, session ->
                val current = profileRepository.readProfile(profileId) ?: return@stored null
                val diagnostic = session ?: openDiagnosticSession(current) ?: return@stored null
                if (diagnostic.profileVersion != current.diagnosticVersion()) return@stored null
                val run = resultRepository.statusRun(profileId, config.key) ?: return@stored null
                val background = mode == ProbeMode.BACKGROUND
                if (background && settingsStore.settings.value.selectedProfileId != profileId.value) return@stored null
                val power = if (background) getSystemService(PowerManager::class.java) else null
                val idleBefore = power?.isDeviceIdleMode == true
                val outcome = probeExecutionService.executeDiagnostic(config, mode, diagnostic) { cancelled ->
                    resultRepository.saveRun(cancelled, run, mode) { statusNetwork.value?.id }
                }
                val result = outcome.result
                val recorded = if (result is ProbeResult.Completed && result.outcome is ProbeOutcome.Failed &&
                    (idleBefore || power?.isDeviceIdleMode == true)
                ) {
                    outcome.copy(result = result.copy(outcome = ProbeOutcome.Inconclusive(InconclusiveReason.DOZE)))
                } else {
                    outcome
                }
                currentCoroutineContext().ensureActive()
                resultRepository.saveRun(recorded, run, mode) { statusNetwork.value?.id }
                recorded.result
            },
        )
    }

    internal val monitoring by lazy {
        val network = combine(statusNetwork, activeNetworkContext) { session, context ->
            MonitoringNetwork(
                sessionId = session?.id?.takeIf { session.networkId == context.snapshot?.id },
                knownOffline = context.knownOffline,
            )
        }.stateIn(applicationScope, SharingStarted.Eagerly, MonitoringNetwork())
        val selectedProfile = settingsStore.settings.map { it.selectedProfileId?.let(::ProfileId) }
            .stateIn(applicationScope, SharingStarted.Eagerly, settingsStore.current().selectedProfileId?.let(::ProfileId))
        val scheduler = MonitoringScheduler(
            elapsedMillis = SystemClock::elapsedRealtime,
            jitterMillis = { maximum -> Random.nextLong(maximum + 1) },
            loadProfile = profileRepository::readProfile,
            isApproved = { isBackgroundApproved(it, userHttpsApprovals.approvedKeys.value) },
            runProbe = probeExecutionCoordinator::runBackground,
            openDiagnosticSession = ::openDiagnosticSession,
            runDiagnosticProbe = probeExecutionCoordinator::runBackground,
        )
        val eligibleProfiles = combine(profiles, userHttpsApprovals.approvedKeys) { stored, approvedKeys ->
            stored.mapNotNullTo(mutableSetOf()) { entry ->
                entry.definition.id.takeIf { hasMonitoringTargets(entry.definition, approvedKeys) }
            }
        }.distinctUntilChanged()
        MonitoringController(this, scheduler, network, selectedProfile, eligibleProfiles)
    }

    internal val updater by lazy {
        Updater(
            context = this,
            settingsStore = settingsStore,
            apiUrl = BuildConfig.UPDATER_TEST_URL.ifBlank { GITHUB_RELEASES_URL },
            testSource = BuildConfig.UPDATER_TEST_SOURCE,
        )
    }

    private val pruneMutex = Mutex()
    private var historyPruned = false

    /**
     * Runs once per process after settings are initialized, so the user's retention choice is
     * authoritative and Activity recreation does not repeat the transaction. A cancellation or
     * failure releases the single-flight gate for the next caller.
     */
    suspend fun pruneHistoryOnce(retentionDays: Int) {
        pruneMutex.withLock {
            if (historyPruned) return
            historyMaintenance.prune(retentionDays)
            historyPruned = true
        }
    }

    private companion object {
        const val DATABASE_NAME = "linksonda.db"
        const val ADMISSION_FILE_NAME = "probe-admission.json"
    }
}

/** The production registry is a single mapping shared by the application and its wiring test. */
internal fun productionRunnerRegistry(
    localAccess: ProbeLocalNetworkAccess = ProbeLocalNetworkAccess(),
): ProbeRunnerRegistry {
    val dns = DnsProbeRunner(localAccess)
    val http = HttpProbeRunner(localAccess)
    val secureDns = SecureDnsProbeRunner(localAccess)
    val socket = SocketProbeRunner(localAccess)
    val icmp = IcmpProbeRunner()
    return ProbeRunnerRegistry(
        mapOf<KClass<out ProbeRequest>, ProbeRunner>(
            ProbeRequest.SystemDns::class to dns,
            ProbeRequest.DirectDns::class to dns,
            ProbeRequest.Http::class to http,
            ProbeRequest.DnsOverHttps::class to secureDns,
            ProbeRequest.DnsOverTls::class to secureDns,
            ProbeRequest.TcpConnect::class to socket,
            ProbeRequest.TlsHandshake::class to socket,
            ProbeRequest.IcmpEcho::class to icmp,
        ),
    )
}
