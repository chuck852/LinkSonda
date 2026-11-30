package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.HttpObservation
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpProbeRunnerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-11-28T12:00:00Z")
    private val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    @Test
    fun getMatchesStatusAndBodyMarker() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "hello marker world".toByteArray())
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/check"), bodyMarker = "marker"),
                admission = admission,
            )

            val completed = completed(result)
            assertEquals(ProbeOutcome.Matched, completed.outcome)
            assertEquals(HttpObservation(200, true), completed.observations.http)
            assertEquals(IpFamily.IPV4, completed.observations.connectedIpFamily)
            assertNotNull(completed.timing.phases[ProbePhase.TCP_CONNECT])
            assertNotNull(completed.timing.phases[ProbePhase.HTTP_FIRST_BYTE])
            assertNull(completed.timing.phases[ProbePhase.TLS_HANDSHAKE])
            assertEquals(
                listOf(
                    ProbeAttempt(
                        targetKey = "HTTP:GET:${server.url("/check")}",
                        protocol = ProbeProtocol.HTTP,
                        role = ProbeAttemptRole.PRIMARY,
                        endpointKey = "127.0.0.1",
                        infrastructureKey = "127.0.0.1",
                    ),
                ),
                admission.attempts,
            )
            assertEquals(1, server.calls().size)
            assertNull(server.failure())
        }
    }

    @Test
    fun headChecksOnlyStatus() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "ignored body".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), method = HttpMethod.HEAD, expected = 200..204),
            )

            val completed = completed(result)
            assertEquals(ProbeOutcome.Matched, completed.outcome)
            assertEquals(HttpObservation(200, null), completed.observations.http)
            assertEquals("HEAD", server.calls().single().method)
        }
    }

    @Test
    fun noContentMatchesWithoutABody() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 204) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), expected = 204..204),
            )

            assertEquals(ProbeOutcome.Matched, completed(result).outcome)
            assertEquals(HttpObservation(204, null), completed(result).observations.http)
        }
    }

    @Test
    fun redirectIsFollowedWithSeparateAdmission() {
        LocalHttpServer { call ->
            when (call.path) {
                "/start" -> HttpResponseSpec(
                    status = 302,
                    headers = mapOf("Location" to "/final"),
                )
                "/final" -> HttpResponseSpec(status = 200, body = "ok".toByteArray())
                else -> HttpResponseSpec(status = 404)
            }
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/start")),
                admission = admission,
            )

            assertEquals(ProbeOutcome.Matched, completed(result).outcome)
            assertEquals(listOf("/start", "/final"), server.calls().map { it.path })
            assertEquals(2, admission.attempts.size)
            assertEquals(ProbeAttemptRole.PRIMARY, admission.attempts[0].role)
            assertEquals("HTTP:GET:${server.url("/start")}", admission.attempts[0].targetKey)
            assertEquals(ProbeAttemptRole.REDIRECT, admission.attempts[1].role)
            assertEquals("HTTP:GET:${server.url("/final")}", admission.attempts[1].targetKey)
        }
    }

    @Test
    fun backgroundHttpsKeepsTheFirst3xxAndNeverAsksToFollowLocation() {
        for (status in listOf(302, 304, 399)) {
            LocalHttpServer(https = true) {
                HttpResponseSpec(status = status, headers = mapOf("Location" to "/separately-approved"))
            }.use { server ->
                // This gate would admit either URL. The runner must still stop at the first hop.
                val admission = RecordingAdmission()
                val result = completed(
                    runProbe(
                        runner(trustTestTls = true),
                        httpRequest(server.url("/start"), expected = 200..399),
                        admission = admission,
                        mode = ProbeMode.BACKGROUND,
                    ),
                )

                assertEquals(ProbeOutcome.Inconclusive(InconclusiveReason.BACKGROUND_REDIRECT_BLOCKED), result.outcome)
                assertEquals(HttpObservation(status), result.observations.http)
                assertEquals(listOf("/start"), server.calls().map { it.path })
                assertEquals(listOf(ProbeAttemptRole.PRIMARY), admission.attempts.map { it.role })
            }
        }
    }

    @Test
    fun cleartextBlockedByPlatformPolicyIsSkippedWithoutNetworkOrAdmission() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 200) }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(cleartextPermitted = { false }),
                request = httpRequest(server.url("/")),
                admission = admission,
            )

            assertEquals(SkipReason.UNSUPPORTED, (result as ProbeResult.Skipped).reason)
            assertTrue(server.calls().isEmpty())
            assertTrue(admission.attempts.isEmpty())
        }
    }

    @Test
    fun redirectRestrictionIsReportedForTheRedirectHop() {
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 429,
                headers = mapOf("Retry-After" to "120"),
            )
        }.use { limited ->
            LocalHttpServer { _ ->
                HttpResponseSpec(
                    status = 302,
                    headers = mapOf("Location" to limited.url("/limited")),
                )
            }.use { origin ->
                val admission = RecordingAdmission()
                val result = runProbe(
                    runner = runner(),
                    request = httpRequest(origin.url("/start")),
                    admission = admission,
                )

                assertEquals(
                    ProbeOutcome.Restricted(
                        RestrictionReason.RATE_LIMITED,
                        fixedNow.plusSeconds(120),
                    ),
                    completed(result).outcome,
                )
                val restriction = admission.restrictions.single()
                assertEquals(RestrictionReason.RATE_LIMITED, restriction.reason)
                assertEquals(fixedNow.plusSeconds(120), restriction.retryAt)
                assertEquals(ProbeAttemptRole.REDIRECT, restriction.attempt.role)
                assertEquals(
                    "HTTP:GET:${limited.url("/limited")}",
                    restriction.attempt.targetKey,
                )
                assertEquals("127.0.0.1", restriction.attempt.endpointKey)
            }
        }
    }

    @Test
    fun redirectAndTransportAttemptsUseTheCurrentSchemeProtocol() {
        LocalHttpServer(https = true) { _ ->
            HttpResponseSpec(status = 200, body = "secure".toByteArray())
        }.use { secure ->
            LocalHttpServer { _ ->
                HttpResponseSpec(
                    status = 302,
                    headers = mapOf("Location" to "https://localhost:${secure.port}/final"),
                )
            }.use { cleartext ->
                val admission = RecordingAdmission()
                val result = runProbe(
                    runner = runner(
                        trustTestTls = true,
                        hostResolver = HostResolver { _, _ ->
                            listOf(InetAddress.getByName("127.0.0.1"))
                        },
                    ),
                    request = httpRequest(cleartext.url("/start")),
                    admission = admission,
                )

                assertEquals(ProbeOutcome.Matched, completed(result).outcome)
                assertEquals(
                    listOf(
                        ProbeAttemptRole.PRIMARY,
                        ProbeAttemptRole.REDIRECT,
                        ProbeAttemptRole.DNS_BOOTSTRAP,
                        ProbeAttemptRole.TRANSPORT,
                    ),
                    admission.attempts.map { it.role },
                )
                assertEquals(
                    listOf(
                        ProbeProtocol.HTTP,
                        ProbeProtocol.HTTPS,
                        ProbeProtocol.DNS_SYSTEM,
                        ProbeProtocol.HTTPS,
                    ),
                    admission.attempts.map { it.protocol },
                )
                assertEquals(
                    "HTTPS:GET:https://localhost:${secure.port}/final",
                    admission.attempts[3].targetKey,
                )
            }
        }
    }

    @Test
    fun httpsRedirectToCleartextIsRejected() {
        LocalHttpServer(https = true) { _ ->
            HttpResponseSpec(
                status = 302,
                headers = mapOf("Location" to "http://127.0.0.1/final"),
            )
        }.use { server ->
            val result = runProbe(
                runner = runner(trustTestTls = true),
                request = httpRequest(server.url("/start")),
            )

            failed(result, FailureReason.HTTP)
            assertEquals(1, server.calls().size)
        }
    }

    @Test
    fun redirectTargetWithUserInfoIsRejectedBeforeTheNextRequest() {
        LocalHttpServer { call ->
            when (call.path) {
                "/start" -> HttpResponseSpec(
                    status = 302,
                    headers = mapOf("Location" to "http://user:secret@127.0.0.1/final"),
                )
                else -> HttpResponseSpec(status = 200, body = "should not be reached".toByteArray())
            }
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/start")),
                admission = admission,
            )

            failed(result, FailureReason.HTTP)
            assertEquals(1, server.calls().size)
            assertEquals(1, admission.attempts.size)
        }
    }

    @Test
    fun redirectAdmissionDenialStopsBeforeTarget() {
        LocalHttpServer { call ->
            when (call.path) {
                "/start" -> HttpResponseSpec(
                    status = 302,
                    headers = mapOf("Location" to "/final"),
                )
                else -> HttpResponseSpec(status = 200, body = "ok".toByteArray())
            }
        }.use { server ->
            val admission = RecordingAdmission(
                listOf(
                    AdmissionDecision.Allowed,
                    AdmissionDecision.Denied(SkipReason.COOLDOWN),
                ),
            )
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/start")),
                admission = admission,
            )

            skipped(result, SkipReason.COOLDOWN)
            assertEquals(1, server.calls().size)
            assertEquals(2, admission.attempts.size)
        }
    }

    @Test
    fun unexpectedBodyMarkerFailsButKeepsStatus() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "hello".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), bodyMarker = "missing"),
            )

            val completed = failed(result, FailureReason.UNEXPECTED_RESPONSE)
            assertEquals(HttpObservation(200, false), completed.observations.http)
        }
    }

    @Test
    fun unexpectedStatusKeepsHttpObservation() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 500, body = "error".toByteArray()) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
            )

            val completed = failed(result, FailureReason.UNEXPECTED_HTTP_STATUS)
            assertEquals(HttpObservation(500), completed.observations.http)
        }
    }

    @Test
    fun serviceUnavailableWithRetryAfterIsRestrictedNotMissingTransport() {
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 503,
                headers = mapOf("Retry-After" to "120"),
                body = "busy".toByteArray(),
            )
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
                admission = admission,
            )

            val completed = completed(result)
            assertEquals(
                ProbeOutcome.Restricted(
                    RestrictionReason.RATE_LIMITED,
                    fixedNow.plusSeconds(120),
                ),
                completed.outcome,
            )
            assertEquals(HttpObservation(503), completed.observations.http)
            val restriction = admission.restrictions.single()
            assertEquals(
                ProbeAttempt(
                    targetKey = "HTTP:GET:${server.url("/")}",
                    protocol = ProbeProtocol.HTTP,
                    role = ProbeAttemptRole.PRIMARY,
                    endpointKey = "127.0.0.1",
                    infrastructureKey = "127.0.0.1",
                ),
                restriction.attempt,
            )
            assertEquals(RestrictionReason.RATE_LIMITED, restriction.reason)
            assertEquals(fixedNow.plusSeconds(120), restriction.retryAt)
        }
    }

    @Test
    fun serviceUnavailableWithZeroRetryAfterIsNotRetried() {
        var requests = 0
        LocalHttpServer { _ ->
            requests += 1
            if (requests == 1) {
                HttpResponseSpec(status = 503, headers = mapOf("Retry-After" to "0"))
            } else {
                HttpResponseSpec(status = 200, body = "recovered".toByteArray())
            }
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
                admission = admission,
            )

            val completed = completed(result)
            assertEquals(
                ProbeOutcome.Restricted(
                    RestrictionReason.RATE_LIMITED,
                    fixedNow,
                ),
                completed.outcome,
            )
            assertEquals(HttpObservation(503), completed.observations.http)
            assertEquals(1, server.calls().size)
            assertEquals(1, admission.attempts.size)
        }
    }

    @Test
    fun expectedServerTimeoutStatusMatchesAsHttp() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 408, body = "server-timeout".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(
                    server.url("/"),
                    expected = 408..408,
                    bodyMarker = "server-timeout",
                ),
            )

            val completed = completed(result)
            assertEquals(ProbeOutcome.Matched, completed.outcome)
            assertEquals(HttpObservation(408, true), completed.observations.http)
        }
    }

    @Test
    fun unexpectedServerTimeoutIsAnHttpStatusNotATransportTimeout() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 408) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
            )

            failed(result, FailureReason.UNEXPECTED_HTTP_STATUS)
            assertEquals(HttpObservation(408), completed(result).observations.http)
        }
    }

    @Test
    fun expectedMisdirectedRequestMatchesAsHttp() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 421, body = "misdirected".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(
                    server.url("/"),
                    expected = 421..421,
                    bodyMarker = "misdirected",
                ),
            )

            val completed = completed(result)
            assertEquals(ProbeOutcome.Matched, completed.outcome)
            assertEquals(HttpObservation(421, true), completed.observations.http)
        }
    }

    @Test
    fun unexpectedMisdirectedRequestIsAnUnexpectedStatus() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 421) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
            )

            failed(result, FailureReason.UNEXPECTED_HTTP_STATUS)
            assertEquals(HttpObservation(421), completed(result).observations.http)
        }
    }

    @Test
    fun firstDnsAddressSucceedsWithoutPersistingUnusedTransportGrants() = runBlocking {
        LocalHttpServer { _ -> HttpResponseSpec(status = 200) }.use { server ->
            val host = "selected-route.test"
            val url = "http://$host:${server.port}/"
            val targetKey = "HTTP:GET:$url"
            val identity = ProbeEndpointIdentity(
                endpointKey = host,
                infrastructureKey = host,
                admissionGroup = "local-http",
                approval = ProbeEndpointApproval.MANUAL_ONLY,
                allowedProtocols = setOf(ProbeProtocol.HTTP),
                allowedTargets = setOf(targetKey),
            )
            val attemptFile = File(temporary.newFolder(), "admission.json")
            val target = ProbeExecutionTarget(identity, ProbeProtocol.HTTP, targetKey)
            val controller = AdmissionController(
                FileAdmissionStore(attemptFile),
                MapPolicyIndex(mapOf(host to identity)),
                AdmissionPolicy(),
                clock,
            )
            val result = runner(
                hostResolver = HostResolver { _, _ ->
                    listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2"))
                },
            ).run(probeRunRequest(httpRequest(url), 3.seconds), controller.scoped(target, ProbeMode.MANUAL))

            assertEquals(ProbeOutcome.Matched, completed(result).outcome)
            assertEquals(1, server.calls().size)
            val persisted = FileAdmissionStore(attemptFile).snapshot()
            // One DNS lookup and one TCP connection cover the entire HTTP hop.
            assertEquals(2, persisted.count(GLOBAL_ADMISSION_SCOPE, fixedNow.minusSeconds(60)))
        }
    }

    @Test
    fun gatewayPersistsOneHttpsAttemptAndObservedBodyBytes() = runBlocking {
        val body = "controlled marker".toByteArray()
        LocalHttpServer(https = true) { HttpResponseSpec(status = 200, body = body) }.use { server ->
            val request = probeRunRequest(httpRequest(server.url("/"), bodyMarker = "marker"), 3.seconds)
            val storeFile = File(temporary.newFolder(), "admission.json")
            val controller = AdmissionController(FileAdmissionStore(storeFile), BuiltInCatalogExecutionSource, clock = clock)
            val service = ProbeExecutionService(
                registry = ProbeRunnerRegistry(mapOf(ProbeRequest.Http::class to runner(trustTestTls = true))),
                captureNetwork = { ProbeNetworkSession(request.network) { true } },
                resolver = CatalogProbeEndpointResolver(),
                gate = controller,
                clock = clock,
            )

            val result = completed(service.execute(request.config, request.mode).result)
            assertEquals(ProbeOutcome.Matched, result.outcome)
            assertNotNull(result.timing.phases[ProbePhase.TLS_HANDSHAKE])
            assertEquals(1, server.calls().size)

            val ledger = FileAdmissionStore(storeFile).snapshot()
            assertEquals(1, ledger.count(GLOBAL_ADMISSION_SCOPE, fixedNow.minusSeconds(60)))
            assertEquals(body.size.toLong(), ledger.transfers.values.single().receivedBytes)
            assertEquals(0L, ledger.transfers.values.single().sentBytes)
        }
    }

    @Test
    fun multipleDnsAddressesAreTriedSequentially() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "second-address".toByteArray())
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(
                    hostResolver = HostResolver { _, _ ->
                        listOf(InetAddress.getByName("127.0.0.2"), InetAddress.getByName("127.0.0.1"))
                    },
                ),
                request = httpRequest("http://multi.test:${server.port}/"),
                admission = admission,
            )

            val completed = completed(result)
            assertEquals(ProbeOutcome.Matched, completed.outcome)
            assertEquals(1, server.calls().size)
            assertEquals(
                listOf(
                    ProbeAttempt(
                        targetKey = "HTTP:GET:http://multi.test:${server.port}/",
                        protocol = ProbeProtocol.HTTP,
                        role = ProbeAttemptRole.PRIMARY,
                        endpointKey = "multi.test",
                        infrastructureKey = "multi.test",
                    ),
                    ProbeAttempt(
                        targetKey = "DNS_SYSTEM:multi.test",
                        protocol = ProbeProtocol.DNS_SYSTEM,
                        role = ProbeAttemptRole.DNS_BOOTSTRAP,
                        endpointKey = "multi.test",
                        infrastructureKey = "system-dns",
                    ),
                    ProbeAttempt(
                        targetKey = "HTTP:GET:http://multi.test:${server.port}/",
                        protocol = ProbeProtocol.HTTP,
                        role = ProbeAttemptRole.TRANSPORT,
                        endpointKey = "multi.test",
                        infrastructureKey = "multi.test",
                    ),
                    ProbeAttempt(
                        targetKey = "HTTP:GET:http://multi.test:${server.port}/",
                        protocol = ProbeProtocol.HTTP,
                        role = ProbeAttemptRole.TRANSPORT,
                        endpointKey = "multi.test",
                        infrastructureKey = "multi.test",
                    ),
                ),
                admission.attempts,
            )
            val tcp = completed.timing.phases[ProbePhase.TCP_CONNECT]
            assertNotNull(tcp)
            assertTrue(tcp!! <= completed.timing.elapsed)
        }
    }

    @Test
    fun denialOfNextResolvedAddressStopsFallback() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "must-not-run".toByteArray())
        }.use { server ->
            val admission = RecordingAdmission(
                listOf(
                    AdmissionDecision.Allowed,
                    AdmissionDecision.Allowed,
                    AdmissionDecision.Allowed,
                    AdmissionDecision.Denied(SkipReason.COOLDOWN),
                ),
            )
            val result = runProbe(
                runner = runner(
                    hostResolver = HostResolver { _, _ ->
                        listOf(InetAddress.getByName("127.0.0.2"), InetAddress.getByName("127.0.0.1"))
                    },
                ),
                request = httpRequest("http://multi.test:${server.port}/"),
                admission = admission,
            )

            skipped(result, SkipReason.COOLDOWN)
            assertTrue(server.calls().isEmpty())
            assertEquals(4, admission.attempts.size)
        }
    }

    @Test
    fun httpProxyConnectionUsesTransportAdmission() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 200) }.use { server ->
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.port))
            val runner = HttpProbeRunner(
                OkHttpClient.Builder().proxy(proxy).build(),
                clock,
                hostResolver = HostResolver { _, _ -> error("The proxy address is already resolved") },
                cleartextPermitted = { true },
            )
            val admission = RecordingAdmission()

            val result = runProbe(runner, httpRequest("http://proxied.test/check"), admission = admission)

            assertEquals(ProbeOutcome.Matched, completed(result).outcome)
            assertEquals(listOf(ProbeAttemptRole.PRIMARY, ProbeAttemptRole.TRANSPORT), admission.attempts.map { it.role })
            assertEquals("/check", server.calls().single().path)
        }
    }

    @Test
    fun explicitSocksProxyDoesNotFallBackToAnUnmeteredSocket() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 200) }.use { server ->
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", server.port))
            val runner = HttpProbeRunner(
                OkHttpClient.Builder().proxy(proxy).build(),
                clock,
                cleartextPermitted = { true },
            )
            val admission = RecordingAdmission()

            val result = runProbe(runner, httpRequest(server.url("/")), admission = admission)

            skipped(result, SkipReason.UNSUPPORTED)
            assertTrue(admission.attempts.isEmpty())
            assertTrue(server.calls().isEmpty())
        }
    }

    @Test
    fun bodyMarkerNearTheLimitIsFound() {
        val marker = "needle-at-the-end"
        val body = ByteArray(HttpProbeRunner.MAX_BODY_BYTES - marker.length) { 'a'.code.toByte() } +
            marker.toByteArray()
        LocalHttpServer { _ -> HttpResponseSpec(status = 200, body = body) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), bodyMarker = marker),
            )

            assertEquals(HttpObservation(200, true), completed(result).observations.http)
            assertEquals(ProbeOutcome.Matched, completed(result).outcome)
        }
    }

    @Test
    fun bodyMarkerWorstCaseMismatchIsRejected() {
        val marker = "a".repeat(128) + "b"
        val body = ByteArray(HttpProbeRunner.MAX_BODY_BYTES) { 'a'.code.toByte() }
        LocalHttpServer { _ -> HttpResponseSpec(status = 200, body = body) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), bodyMarker = marker),
            )

            assertEquals(HttpObservation(200, false), completed(result).observations.http)
            failed(result, FailureReason.UNEXPECTED_RESPONSE)
        }
    }

    @Test
    fun bodyTimeoutPreservesTheReceivedStatus() {
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 200,
                body = ByteArray(10_000) { 'a'.code.toByte() },
                bodyChunkSize = 100,
                bodyChunkMillis = 100,
            )
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), bodyMarker = "never"),
                timeout = 100.milliseconds,
            )

            val completed = failed(result, FailureReason.TIMEOUT)
            assertEquals(HttpObservation(200), completed.observations.http)
        }
    }

    @Test
    fun tooManyRequestsAcceptsHttpDateRetryAfter() {
        val retryAt = Instant.parse("2026-11-28T12:30:00Z")
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 429,
                headers = mapOf("Retry-After" to "Sat, 28 Nov 2026 12:30:00 GMT"),
            )
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
                admission = admission,
            )

            assertEquals(
                ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED, retryAt),
                completed(result).outcome,
            )
            val restriction = admission.restrictions.single()
            assertEquals(RestrictionReason.RATE_LIMITED, restriction.reason)
            assertEquals(retryAt, restriction.retryAt)
            assertEquals("HTTP:GET:${server.url("/")}", restriction.attempt.targetKey)
        }
    }

    @Test
    fun hugeRetryAfterIsIgnoredInsteadOfFailingTheRun() {
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 503,
                headers = mapOf("Retry-After" to "9223372036854775807"),
            )
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
            )

            assertNull(server.failure())
            val completed = completed(result)
            assertEquals(
                ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED, null),
                completed.outcome,
            )
            assertEquals(HttpObservation(503), completed.observations.http)
        }
    }

    @Test
    fun cloudflareChallengeOverridesExpectedStatusAndReportsRetryAfter() {
        LocalHttpServer {
            HttpResponseSpec(
                status = 200,
                headers = mapOf("CF-Mitigated" to "challenge", "Retry-After" to "120"),
            )
        }.use { server ->
            val admission = RecordingAdmission()
            val result = completed(runProbe(runner(), httpRequest(server.url("/")), admission = admission))
            val retryAt = fixedNow.plusSeconds(120)

            assertEquals(ProbeOutcome.Restricted(RestrictionReason.CHALLENGE, retryAt), result.outcome)
            assertEquals(HttpObservation(200), result.observations.http)
            assertEquals(
                RecordedRestriction(admission.attempts.single(), RestrictionReason.CHALLENGE, retryAt),
                admission.restrictions.single(),
            )
            assertEquals(1, server.calls().size)
        }
    }

    @Test
    fun httpsChallengeReportsTheRedirectHopAndStopsFollowingRedirects() {
        LocalHttpServer(https = true) { call ->
            when (call.path) {
                "/start" -> HttpResponseSpec(status = 302, headers = mapOf("Location" to "/challenge"))
                "/challenge" -> HttpResponseSpec(
                    status = 302,
                    headers = mapOf("cf-mitigated" to "challenge", "Location" to "/unexpected"),
                )
                else -> HttpResponseSpec(status = 200)
            }
        }.use { server ->
            val admission = RecordingAdmission()
            val result = completed(
                runProbe(
                    runner(trustTestTls = true),
                    httpRequest(server.url("/start")),
                    admission = admission,
                ),
            )

            assertEquals(ProbeOutcome.Restricted(RestrictionReason.CHALLENGE), result.outcome)
            assertEquals(HttpObservation(302), result.observations.http)
            assertEquals(listOf("/start", "/challenge"), server.calls().map { it.path })
            val restriction = admission.restrictions.single()
            assertEquals(RestrictionReason.CHALLENGE, restriction.reason)
            assertEquals(ProbeAttemptRole.REDIRECT, restriction.attempt.role)
            assertEquals(ProbeProtocol.HTTPS, restriction.attempt.protocol)
            assertEquals("HTTPS:GET:${server.url("/challenge")}", restriction.attempt.targetKey)
        }
    }

    @Test
    fun forbiddenIsAccessDeniedAndReported() {
        LocalHttpServer { _ -> HttpResponseSpec(status = 403) }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
                admission = admission,
            )

            assertEquals(
                ProbeOutcome.Restricted(RestrictionReason.ACCESS_DENIED),
                completed(result).outcome,
            )
            val restriction = admission.restrictions.single()
            assertEquals(RestrictionReason.ACCESS_DENIED, restriction.reason)
            assertNull(restriction.retryAt)
            assertEquals("HTTP:GET:${server.url("/")}", restriction.attempt.targetKey)
        }
    }

    @Test
    fun rateLimitedResponseCoolsTheTargetForTheNextExecution() = runBlocking {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 429, headers = mapOf("Retry-After" to "120"))
        }.use { server ->
            val url = server.url("/")
            val targetKey = "HTTP:GET:$url"
            val identity = ProbeEndpointIdentity(
                endpointKey = "127.0.0.1",
                infrastructureKey = "127.0.0.1",
                admissionGroup = "local-http",
                approval = ProbeEndpointApproval.MANUAL_ONLY,
                allowedProtocols = setOf(ProbeProtocol.HTTP),
                allowedTargets = setOf(targetKey),
            )
            val controller = AdmissionController(
                FileAdmissionStore(File(temporary.newFolder(), "admission.json")),
                MapPolicyIndex(mapOf("127.0.0.1" to identity)),
                AdmissionPolicy(),
                clock,
            )
            val target = ProbeExecutionTarget(identity, ProbeProtocol.HTTP, targetKey)

            val result = runner().run(
                probeRunRequest(httpRequest(url), 3.seconds),
                controller.scoped(target, ProbeMode.MANUAL),
            )

            assertEquals(
                ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED, fixedNow.plusSeconds(120)),
                completed(result).outcome,
            )
            val denied = controller.authorizeExecution(target, ProbeMode.MANUAL)
            assertTrue("$denied", denied is AdmissionDecision.Denied)
            denied as AdmissionDecision.Denied
            assertEquals(SkipReason.COOLDOWN, denied.reason)
            assertTrue(
                "${denied.nextAllowedAt}",
                denied.nextAllowedAt != null && denied.nextAllowedAt!!.isAfter(fixedNow.plusSeconds(60)),
            )
        }
    }

    @Test
    fun timeoutIsReportedAsTransportTimeout() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "late".toByteArray(), delayBeforeHeadersMillis = 500)
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/")),
                timeout = 100.milliseconds,
            )

            failed(result, FailureReason.TIMEOUT)
            assertTrue(completed(result).timing.elapsed < 1.seconds)
        }
    }

    @Test
    fun untrustedTlsCertificateFailsAsTls() {
        LocalHttpServer(https = true) { _ ->
            HttpResponseSpec(status = 200, body = "secure".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = HttpProbeRunner(OkHttpClient(), clock),
                request = httpRequest(server.url("/")),
            )

            failed(result, FailureReason.TLS)
        }
    }

    @Test
    fun trustedTlsCertificateMatchesAndRecordsTlsPhase() {
        LocalHttpServer(https = true) { _ ->
            HttpResponseSpec(status = 200, body = "secure".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = runner(trustTestTls = true),
                request = httpRequest(server.url("/")),
            )

            val completed = completed(result)
            assertEquals(ProbeOutcome.Matched, completed.outcome)
            val tls = completed.timing.phases[ProbePhase.TLS_HANDSHAKE]
            val tcp = completed.timing.phases[ProbePhase.TCP_CONNECT]
            assertNotNull(tls)
            assertNotNull(tcp)
            assertTrue(tcp!! + tls!! <= completed.timing.elapsed)
        }
    }

    @Test
    fun ipv6LiteralIsSupportedWithoutDns() {
        assumeTrue(ipv6LoopbackAvailable())
        LocalHttpServer(bindAddress = "::1") { _ ->
            HttpResponseSpec(status = 200, body = "v6".toByteArray())
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), family = IpFamily.IPV6),
            )

            assertEquals(ProbeOutcome.Matched, completed(result).outcome)
            assertNull(completed(result).timing.phases[ProbePhase.DNS])
        }
    }

    @Test
    fun dnsFailureIsSeparateFromTcpFailure() {
        val result = runProbe(
            runner = runner(
                hostResolver = HostResolver { _, _ ->
                    throw UnknownHostException("unresolvable.test")
                },
            ),
            request = httpRequest("http://unresolvable.test/"),
        )

        failed(result, FailureReason.DNS)
        assertNull(completed(result).timing.phases[ProbePhase.TCP_CONNECT])
    }

    @Test
    fun reusedConnectionCountsAnHttpRequestWithoutInventingDnsTcpOrTlsPhases() = runBlocking {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "reuse".toByteArray())
        }.use { server ->
            val url = server.url("/")
            val targetKey = "HTTP:GET:$url"
            val identity = ProbeEndpointIdentity(
                endpointKey = "127.0.0.1",
                infrastructureKey = "127.0.0.1",
                admissionGroup = "local-http",
                approval = ProbeEndpointApproval.MANUAL_ONLY,
                allowedProtocols = setOf(ProbeProtocol.HTTP),
                allowedTargets = setOf(targetKey),
            )
            val store = FileAdmissionStore(File(temporary.newFolder(), "admission.json"))
            val controller = AdmissionController(
                store,
                MapPolicyIndex(mapOf("127.0.0.1" to identity)),
                AdmissionPolicy(groupMinimumInterval = 0.seconds),
                clock,
            )
            val target = ProbeExecutionTarget(identity, ProbeProtocol.HTTP, targetKey)
            val runner = runner()
            suspend fun run() = completed(
                runner.run(probeRunRequest(httpRequest(url), 3.seconds), controller.scoped(target, ProbeMode.MANUAL)),
            )
            val first = run()
            val second = run()

            assertEquals(ProbeOutcome.Matched, first.outcome)
            assertEquals(ProbeOutcome.Matched, second.outcome)
            assertNotNull(first.timing.phases[ProbePhase.TCP_CONNECT])
            assertNull(second.timing.phases[ProbePhase.TCP_CONNECT])
            assertNull(second.timing.phases[ProbePhase.DNS])
            assertNull(second.timing.phases[ProbePhase.TLS_HANDSHAKE])
            assertEquals(2, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, fixedNow.minusSeconds(60)))
        }
    }

    @Test
    fun externalCancellationDuringSlowBodyIsPrompt() {
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 200,
                body = ByteArray(1024 * 1024) { 'a'.code.toByte() },
                bodyChunkMillis = 50,
                bodyChunkSize = 1024,
            )
        }.use { server ->
            val started = System.nanoTime()
            assertThrows(TimeoutCancellationException::class.java) {
                runBlocking {
                    withTimeout(100.milliseconds) {
                        runner().run(
                            probeRunRequest(
                                httpRequest(server.url("/"), bodyMarker = "absent"),
                                5.seconds,
                            ),
                            RecordingAdmission(),
                        )
                    }
                }
            }
            assertTrue(System.nanoTime() - started < 1_000_000_000L)
        }
    }

    @Test
    fun slowResponseBodyIsStillBoundedByTheTimeout() {
        LocalHttpServer { _ ->
            HttpResponseSpec(
                status = 200,
                body = "slow-body".toByteArray(),
                bodyChunkMillis = 200,
                bodyChunkSize = 1,
            )
        }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), bodyMarker = "body"),
                timeout = 100.milliseconds,
            )

            failed(result, FailureReason.TIMEOUT)
            assertTrue(completed(result).timing.elapsed < 1.seconds)
        }
    }

    @Test
    fun redirectLoopStopsAfterTheConfiguredLimit() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 302, headers = mapOf("Location" to "/loop"))
        }.use { server ->
            val admission = RecordingAdmission()
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/loop")),
                admission = admission,
            )

            failed(result, FailureReason.HTTP)
            assertEquals(4, server.calls().size)
            assertEquals(4, admission.attempts.size)
        }
    }

    @Test
    fun familyFilterMakesAMismatchedDnsResultADnsFailure() {
        val result = runProbe(
            runner = runner(
                hostResolver = HostResolver { _, _ -> listOf(InetAddress.getByName("::1")) },
            ),
            request = httpRequest("http://family.test/", family = IpFamily.IPV4),
        )

        failed(result, FailureReason.DNS)
    }

    @Test
    fun externalCancellationPropagatesInsteadOfBecomingATimeoutResult() {
        LocalHttpServer { _ ->
            HttpResponseSpec(status = 200, body = "late".toByteArray(), delayBeforeHeadersMillis = 2_000)
        }.use { server ->
            assertThrows(TimeoutCancellationException::class.java) {
                runBlocking {
                    withTimeout(100.milliseconds) {
                        runner().run(
                            probeRunRequest(httpRequest(server.url("/")), 5.seconds),
                            RecordingAdmission(),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun bodyMarkerBeyondTheLimitIsNotClaimedAsFound() {
        val marker = "after-limit"
        val body = ByteArray(HttpProbeRunner.MAX_BODY_BYTES + 1) { 'a'.code.toByte() } + marker.toByteArray()
        LocalHttpServer { _ -> HttpResponseSpec(status = 200, body = body) }.use { server ->
            val result = runProbe(
                runner = runner(),
                request = httpRequest(server.url("/"), bodyMarker = marker),
            )

            assertEquals(HttpObservation(200, false), completed(result).observations.http)
            failed(result, FailureReason.UNEXPECTED_RESPONSE)
        }
    }

    private fun runner(
        trustTestTls: Boolean = false,
        hostResolver: HostResolver = SystemHostResolver(),
        cleartextPermitted: (String) -> Boolean = { true },
    ): HttpProbeRunner {
        val builder = OkHttpClient.Builder()
        if (trustTestTls) {
            builder.sslSocketFactory(TestTls.clientContext.socketFactory, TestTls.clientTrustManager)
        }
        return HttpProbeRunner(builder.build(), clock, hostResolver, cleartextPermitted)
    }

    private fun runProbe(
        runner: HttpProbeRunner,
        request: ProbeRequest,
        timeout: Duration = 3.seconds,
        admission: ProbeAdmission = RecordingAdmission(),
        mode: ProbeMode = ProbeMode.MANUAL,
    ): ProbeResult = runBlocking {
        runner.run(probeRunRequest(request, timeout).copy(mode = mode), admission)
    }

    private fun httpRequest(
        url: String,
        method: HttpMethod = HttpMethod.GET,
        expected: IntRange = 200..299,
        bodyMarker: String? = null,
        family: IpFamily? = null,
    ): ProbeRequest.Http = ProbeRequest.Http(
        url = URI(url),
        method = method,
        expected = HttpExpectation(expected, bodyMarker),
        family = family,
    )

    private fun probeRunRequest(request: ProbeRequest, timeout: Duration): ProbeRunRequest =
        ProbeRunRequest(
            config = ProbeConfig(ProbeId("test-http"), "Test HTTP probe", request, timeout),
            network = NetworkSnapshot(
                id = NetworkId("local-test"),
                capturedAt = Instant.now(),
                transports = setOf(NetworkTransport.ETHERNET),
                ipFamilies = setOf(IpFamily.IPV4, IpFamily.IPV6),
                validation = NetworkValidation.VALIDATED,
            ),
            mode = ProbeMode.MANUAL,
        )

    private fun completed(result: ProbeResult): ProbeResult.Completed {
        assertTrue("Expected Completed, got $result", result is ProbeResult.Completed)
        return result as ProbeResult.Completed
    }

    private fun failed(result: ProbeResult, reason: FailureReason): ProbeResult.Completed {
        val completed = completed(result)
        assertEquals(ProbeOutcome.Failed(reason), completed.outcome)
        return completed
    }

    private fun skipped(result: ProbeResult, reason: SkipReason): ProbeResult.Skipped {
        assertTrue("Expected Skipped, got $result", result is ProbeResult.Skipped)
        val skipped = result as ProbeResult.Skipped
        assertEquals(reason, skipped.reason)
        return skipped
    }

    private data class RecordedRestriction(
        val attempt: ProbeAttempt,
        val reason: RestrictionReason,
        val retryAt: Instant?,
    )

    private class RecordingAdmission(
        private val decisions: List<AdmissionDecision> = listOf(AdmissionDecision.Allowed),
    ) : ProbeAdmission {
        val attempts = mutableListOf<ProbeAttempt>()
        val restrictions = mutableListOf<RecordedRestriction>()

        override suspend fun authorize(attempt: ProbeAttempt): AdmissionDecision {
            attempts += attempt
            return decisions.getOrElse(attempts.lastIndex) { AdmissionDecision.Allowed }
        }

        override suspend fun reportRestriction(
            attempt: ProbeAttempt,
            reason: RestrictionReason,
            retryAt: Instant?,
        ) {
            restrictions += RecordedRestriction(attempt, reason, retryAt)
        }
    }
}
