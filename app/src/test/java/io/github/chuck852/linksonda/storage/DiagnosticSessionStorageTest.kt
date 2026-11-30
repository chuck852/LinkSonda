package io.github.chuck852.linksonda.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.CertificateFailure
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.DiagnosticInterruption
import io.github.chuck852.linksonda.domain.DiagnosticSource
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.PeerTransport
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAdmissionGate
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import io.github.chuck852.linksonda.domain.StageOutcome
import io.github.chuck852.linksonda.domain.TransferLayer
import io.github.chuck852.linksonda.domain.diagnosticVersion
import io.github.chuck852.linksonda.network.CatalogProbeEndpointResolver
import io.github.chuck852.linksonda.network.DnsProbeRunner
import io.github.chuck852.linksonda.network.HttpProbeRunner
import io.github.chuck852.linksonda.network.HttpResponseSpec
import io.github.chuck852.linksonda.network.LocalHttpServer
import io.github.chuck852.linksonda.network.ProbeExecutionService
import io.github.chuck852.linksonda.network.ProbeNetworkSession
import io.github.chuck852.linksonda.network.ProbeRunnerRegistry
import io.github.chuck852.linksonda.network.UdpDnsServer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DiagnosticSessionStorageTest {
    private val point = MeasurementPoint(MeasurementOrigin.ANDROID, "fixture-phone")
    private val rawNetwork = StorageFixtures.network()
    private val clock = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC)
    private lateinit var database: LinkSondaDatabase
    private lateinit var profiles: RoomProfileRepository
    private lateinit var results: RoomResultRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, LinkSondaDatabase::class.java).build()
        profiles = RoomProfileRepository(database)
        results = RoomResultRepository(database, point)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun readsRealWireAndHttpFactsFromOneStoredSession() = runBlocking {
        UdpDnsServer(handler = ::answerDns).use { dns ->
            LocalHttpServer { call ->
                if (call.index == 1) {
                    HttpResponseSpec(
                        status = 302,
                        headers = mapOf("Location" to "/private-path?api_key=fixture-secret", "Set-Cookie" to "auth=fixture-cookie"),
                    )
                } else {
                    HttpResponseSpec(status = 404, body = "fixture-private-body".encodeToByteArray())
                }
            }.use { http ->
                val dnsConfig = dnsProbe(dns.port)
                val httpConfig = httpProbe(http.url("/start"))
                val profile = profile(dnsConfig, httpConfig)
                profiles.saveProfile(profile)
                val service = service()
                val session = checkNotNull(service.openDiagnosticSession(profile, point, "fixture-catalog"))
                assertEquals(clock.instant(), session.startedAt)
                assertEquals(profile.diagnosticVersion(), session.profileVersion)
                assertEquals("fixture-catalog", session.catalogVersion)
                assertNotEquals(profile.copy(disabledProbeIds = setOf(dnsConfig.id)).diagnosticVersion(), session.profileVersion)

                save(service, profile, dnsConfig, session)
                save(service, profile, httpConfig, session)
                val stored = results.observeDiagnosticSession(session.id, point).first().associateBy { it.context.probe }
                assertEquals(setOf(dnsConfig.key, httpConfig.key), stored.keys)
                assertTrue(stored.values.all { it.diagnosticSession == session && it.networkAtRun == rawNetwork })

                val dnsResult = stored.getValue(dnsConfig.key) as ProbeResult.Completed
                val dnsFacts = checkNotNull(dnsResult.diagnosticFacts)
                val response = dnsFacts.dns.single()
                assertEquals(DnsQuestion("diagnostics.test", 1), response.question)
                assertEquals(DiagnosticSource.DNS_WIRE, response.source)
                assertEquals(0, response.responseCode)
                assertEquals(true, response.authoritative)
                assertEquals(true, response.authenticatedData)
                assertEquals(listOf(5, 1, 28), response.answers.map { it.type })
                assertEquals(listOf("goal.test", "192.0.2.55", "2001:db8:0:0:0:0:0:5"), response.answers.map { it.value })
                assertTrue(response.answers.all { it.ttlSeconds == 60L })
                val dnsPeer = dnsFacts.peers.single()
                assertEquals("127.0.0.1", dnsPeer.ip)
                assertEquals(IpFamily.IPV4, dnsPeer.family)
                assertEquals(PeerTransport.DATAGRAM, dnsPeer.transport)
                val dnsTransfer = dnsFacts.transfer.single()
                val query = checkNotNull(dns.query())
                assertEquals(TransferLayer.DNS_MESSAGE, dnsTransfer.layer)
                assertEquals(query.size.toLong(), dnsTransfer.sentBytes)
                assertEquals(answerDns(query).size.toLong(), dnsTransfer.receivedBytes)

                val httpResult = stored.getValue(httpConfig.key) as ProbeResult.Completed
                val httpFacts = checkNotNull(httpResult.diagnosticFacts)
                assertEquals(ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS), httpResult.outcome)
                assertEquals(404, httpResult.observations.http?.statusCode)
                assertEquals(listOf(302, 404), httpFacts.http.map { it.statusCode })
                assertEquals("127.0.0.1", httpFacts.peers.last().ip)
                assertEquals(http.port, httpFacts.peers.last().port)
                assertEquals(listOf("http/1.1"), httpFacts.http.mapNotNull { it.protocol }.distinct())
                assertEquals(http.url("/").removeSuffix("/"), httpFacts.redirects.single().destinationOrigin)
                assertEquals(StageOutcome.RESPONSE, httpFacts.stages.last { it.stage == DiagnosticStage.HTTP }.outcome)
                val serialized = StorageConverters().resultToString(httpResult)
                assertFalse(serialized.contains("private-path"))
                assertFalse(serialized.contains("fixture-secret"))
                assertFalse(serialized.contains("fixture-cookie"))
                assertFalse(serialized.contains("fixture-private-body"))
            }
        }
    }

    @Test
    fun certificateFailureIsRecordedWithoutKeepingCertificateData() = runBlocking {
        LocalHttpServer(https = true) { HttpResponseSpec(status = 200) }.use { http ->
            val config = httpProbe(http.url())
            val profile = profile(config)
            profiles.saveProfile(profile)
            val service = service()
            val session = checkNotNull(service.openDiagnosticSession(profile, point, "fixture-catalog"))
            save(service, profile, config, session)
            val result = results.observeDiagnosticSession(session.id, point).first().single() as ProbeResult.Completed
            val facts = checkNotNull(result.diagnosticFacts)
            assertEquals(ProbeOutcome.Failed(FailureReason.TLS), result.outcome)
            assertEquals("127.0.0.1", facts.tls.single().hostname)
            assertEquals(CertificateFailure.TRUST_OR_VALIDATION, facts.tls.single().certificateFailure)
            assertTrue(facts.http.isEmpty())
        }
    }

    @Test
    fun handoverAndRemotePointsCannotFeedLocalHistory() = runBlocking {
        var captured = ProbeNetworkSession(rawNetwork, "old-network-session") { true }
        val config = dnsProbe(5353)
        val profile = profile(config)
        profiles.saveProfile(profile)
        val service = service { captured }
        val session = checkNotNull(service.openDiagnosticSession(profile, point, "fixture-catalog"))

        captured = ProbeNetworkSession(rawNetwork.copy(id = NetworkId("new-network")), "new-network-session") { true }
        val handover = save(service, profile, config, session) as ProbeResult.Skipped
        assertEquals(DiagnosticInterruption.NETWORK_CHANGED, handover.diagnosticFacts?.interruption)
        assertEquals(rawNetwork.id, handover.context.networkId)
        assertTrue(results.observeResults(handover.context.copy(networkId = captured.snapshot.id)).first().isEmpty())

        val remote = MeasurementPoint(MeasurementOrigin.SSH_HOST, point.id)
        val foreignPhone = MeasurementPoint(MeasurementOrigin.ANDROID, "another-phone")
        for (other in listOf(remote, foreignPhone)) {
            val foreignNetwork = rawNetwork.copy(validation = NetworkValidation.UNVALIDATED)
            results.saveResult(
                handover.copy(diagnosticSession = session.copy(point = other, network = foreignNetwork), networkAtRun = foreignNetwork),
                foreignNetwork,
            )
            assertEquals(other, results.observeDiagnosticSession(session.id, other).first().single().diagnosticSession?.point)
        }
        database.openHelper.readableDatabase.query(
            "SELECT validation FROM network_snapshots WHERE network_id = ?",
            arrayOf(rawNetwork.id.value),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(rawNetwork.validation.name, cursor.getString(0))
        }
        assertEquals(listOf(handover), results.observeResults(handover.context).first())
        assertEquals(listOf(handover), results.observeDiagnosticSession(session.id, point).first())
        assertNull(results.observeStatus(profile.id, session.networkSessionId!!, rawNetwork.id).first().reductions[config.key])
    }

    @Test
    fun cancellingRealDnsRetainsBytesAndDoesNotCountFailure() = runBlocking {
        UdpDnsServer(handler = { null }).use { dns ->
            val config = dnsProbe(dns.port)
            val profile = profile(config)
            profiles.saveProfile(profile)
            val service = service()
            val session = checkNotNull(service.openDiagnosticSession(profile, point, "fixture-catalog"))
            val work = launch { save(service, profile, config, session) }
            assertTrue(withContext(Dispatchers.IO) { dns.awaitReceived() })
            work.cancelAndJoin()
            val result = results.observeDiagnosticSession(session.id, point).first().single() as ProbeResult.Skipped
            assertEquals(SkipReason.CANCELLED, result.reason)
            assertEquals(DiagnosticInterruption.CANCELLED, result.diagnosticFacts?.interruption)
            assertEquals(dns.query()?.size?.toLong(), result.diagnosticFacts?.transfer?.single()?.sentBytes)
            assertNull(results.observeStatus(profile.id, session.networkSessionId!!, rawNetwork.id).first().reductions[config.key])
        }
    }

    @Test
    fun aManualSuccessAndAConfirmedMonitoringSuccessAreSeparate() = runBlocking {
        LocalHttpServer { HttpResponseSpec(status = 200) }.use { http ->
            val config = httpProbe(http.url())
            val profile = profile(config)
            profiles.saveProfile(profile)
            val service = service()
            val manual = checkNotNull(service.openDiagnosticSession(profile, point, "fixture-catalog"))
            val result = save(service, profile, config, manual) as ProbeResult.Completed
            assertEquals(ProbeOutcome.Matched, result.outcome)
            val networkSessionId = checkNotNull(manual.networkSessionId)
            assertNull(results.observeStatus(profile.id, networkSessionId, rawNetwork.id).first().reductions[config.key])

            val periodic = checkNotNull(service.openDiagnosticSession(profile, point, "fixture-catalog", networkSessionId))
            assertNotEquals(manual.id, periodic.id)
            val completed = save(service, profile, config, periodic, ProbeMode.BACKGROUND)
            assertEquals(ProbeMode.BACKGROUND, completed.executionMode)
            assertEquals(ProbeMode.BACKGROUND, completed.diagnosticSession?.mode)
            val status = results.observeStatus(profile.id, networkSessionId, rawNetwork.id).first().reductions.getValue(config.key)
            assertEquals(ProbeStatus.UP, status.confirmedStatus)
            assertEquals(periodic.id, status.state.lastCompleted?.diagnosticSession?.id)
        }
    }

    private fun service(capture: () -> ProbeNetworkSession = { ProbeNetworkSession(rawNetwork, "fixture-network") { true } }) =
        ProbeExecutionService(
            registry = ProbeRunnerRegistry(
                mapOf(
                    ProbeRequest.DirectDns::class to DnsProbeRunner(),
                    ProbeRequest.Http::class to HttpProbeRunner(OkHttpClient(), clock, cleartextPermitted = { true }),
                ),
            ),
            captureNetwork = capture,
            resolver = CatalogProbeEndpointResolver(),
            gate = object : ProbeAdmissionGate {
                override suspend fun authorizeExecution(target: ProbeExecutionTarget, mode: ProbeMode) =
                    AdmissionDecision.Allowed

                override fun scoped(target: ProbeExecutionTarget, mode: ProbeMode) =
                    ProbeAdmission { AdmissionDecision.Allowed }
            },
            clock = clock,
        )

    private suspend fun save(
        service: ProbeExecutionService,
        profile: MonitoringProfile,
        config: ProbeConfig,
        session: DiagnosticSession,
        mode: ProbeMode = ProbeMode.MANUAL,
    ): ProbeResult {
        val run = checkNotNull(results.statusRun(profile.id, config.key))
        val result = service.executeDiagnostic(config, mode, session) { cancelled ->
            results.saveRun(cancelled, run, mode) { session.networkSessionId }
        }
        results.saveRun(result, run, mode) { session.networkSessionId }
        return results.observeDiagnosticSession(session.id, session.point).first().last { it.context.probe == config.key }
    }

    private fun profile(vararg probes: ProbeConfig) = StorageFixtures.profile().let { original ->
        original.copy(preset = original.preset.copy(probes = probes.toList()), groups = emptyList())
    }

    private fun dnsProbe(port: Int) = ProbeConfig(
        id = ProbeId("fixture-dns"),
        name = "DNS fixture",
        request = ProbeRequest.DirectDns(SocketEndpoint("127.0.0.1", port), DnsTransport.UDP,
            DnsQuestion("diagnostics.test", 1), DnsExpectation(0, true)),
        timeout = 5.seconds,
    )

    private fun httpProbe(url: String) = ProbeConfig(
        id = ProbeId("fixture-http"),
        name = "HTTP fixture",
        request = ProbeRequest.Http(URI(url), HttpMethod.GET, HttpExpectation(200..299)),
        timeout = 5.seconds,
    )

    private fun answerDns(query: ByteArray): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            val target = byteArrayOf(4) + "goal".encodeToByteArray() + byteArrayOf(4) + "test".encodeToByteArray() + byteArrayOf(0)
            out.write(query, 0, 2)
            out.writeShort(0x85a0)
            out.writeShort(1)
            out.writeShort(3)
            out.writeShort(0)
            out.writeShort(0)
            out.write(query, 12, query.size - 12)
            out.writeRecord(byteArrayOf(0xc0.toByte(), 0x0c), 5, target)
            out.writeRecord(target, 1, byteArrayOf(192.toByte(), 0, 2, 55))
            out.writeRecord(target, 28, InetAddress.getByName("2001:db8::5").address)
        }
        return buffer.toByteArray()
    }

    private fun DataOutputStream.writeRecord(owner: ByteArray, type: Int, payload: ByteArray) {
        write(owner)
        writeShort(type)
        writeShort(1)
        writeInt(60)
        writeShort(payload.size)
        write(payload)
    }
}
