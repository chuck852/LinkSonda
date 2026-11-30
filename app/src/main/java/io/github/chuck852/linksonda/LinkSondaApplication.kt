package io.github.chuck852.linksonda

import android.app.Application
import androidx.room.Room
import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeHistoryRepository
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeRunner
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.execution.ProbeExecutionCoordinator
import io.github.chuck852.linksonda.network.AdmissionController
import io.github.chuck852.linksonda.network.AndroidNetworkSnapshotProvider
import io.github.chuck852.linksonda.network.CatalogProbeEndpointResolver
import io.github.chuck852.linksonda.network.DnsProbeRunner
import io.github.chuck852.linksonda.network.FileAdmissionStore
import io.github.chuck852.linksonda.network.HttpProbeRunner
import io.github.chuck852.linksonda.network.IcmpProbeRunner
import io.github.chuck852.linksonda.network.ProbeExecutionService
import io.github.chuck852.linksonda.network.ProbeLocalNetworkAccess
import io.github.chuck852.linksonda.network.ProbeRunnerRegistry
import io.github.chuck852.linksonda.network.SecureDnsProbeRunner
import io.github.chuck852.linksonda.network.SocketProbeRunner
import io.github.chuck852.linksonda.settings.DataStoreSettingsStorage
import io.github.chuck852.linksonda.settings.PersistentSettingsStore
import io.github.chuck852.linksonda.settings.SettingsStore
import io.github.chuck852.linksonda.storage.HistoryMaintenance
import io.github.chuck852.linksonda.storage.LinkSondaDatabase
import io.github.chuck852.linksonda.storage.RoomProfileRepository
import io.github.chuck852.linksonda.storage.RoomProbeHistoryRepository
import io.github.chuck852.linksonda.storage.RoomResultRepository
import io.github.chuck852.linksonda.updater.GITHUB_RELEASES_URL
import io.github.chuck852.linksonda.updater.Updater
import java.io.File
import java.time.Clock
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            .addMigrations(LinkSondaDatabase.MIGRATION_1_2, LinkSondaDatabase.MIGRATION_2_3)
            .build()
    }

    val profileRepository by lazy { RoomProfileRepository(database) }
    internal val profiles by lazy {
        profileRepository.observeStoredProfiles().stateIn(applicationScope, SharingStarted.Eagerly, emptyList())
    }
    val resultRepository by lazy { RoomResultRepository(database) }
    val historyMaintenance by lazy { HistoryMaintenance(database) }
    val probeHistoryRepository: ProbeHistoryRepository by lazy {
        RoomProbeHistoryRepository(database)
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
        AdmissionController(
            store = FileAdmissionStore(File(filesDir, ADMISSION_FILE_NAME)),
            policyIndex = BuiltInCatalogExecutionSource,
        )
    }

    private val localNetworkAccess by lazy { ProbeLocalNetworkAccess.android(this) }
    private val runnerRegistry by lazy { productionRunnerRegistry(localNetworkAccess) }

    /** The only production execution entry point; the admission controller stays private. */
    val probeExecutionGateway: ProbeExecutionGateway by lazy {
        ProbeExecutionService(
            registry = runnerRegistry,
            captureNetwork = networkSnapshotProvider::captureSession,
            resolver = CatalogProbeEndpointResolver(BuiltInCatalogExecutionSource),
            gate = admissionController,
            clock = Clock.systemUTC(),
            localAccess = localNetworkAccess,
        )
    }

    val probeExecutionCoordinator: ProbeExecutionCoordinator by lazy {
        ProbeExecutionCoordinator(
            gateway = probeExecutionGateway,
            results = resultRepository,
            history = probeHistoryRepository,
            network = networkSnapshotProvider,
            scope = applicationScope,
            probeEnabled = profileRepository::probeEnabled,
            executeStored = stored@{ profileId, config, mode ->
                val run = resultRepository.statusRun(profileId, config.key) ?: return@stored
                val outcome = probeExecutionGateway.execute(config, mode)
                currentCoroutineContext().ensureActive()
                resultRepository.saveRun(outcome, run) { statusNetwork.value?.id }
            },
        )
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
