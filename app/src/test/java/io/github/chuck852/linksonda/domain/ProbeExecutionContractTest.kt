package io.github.chuck852.linksonda.domain

import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProbeExecutionContractTest {
    private val key = ProbeKey(ProbeId("probe"), ProbeRevision(1))
    private val network = NetworkId("network")

    @Test
    fun preNetworkSkipMayOmitSnapshot() {
        val result = ProbeResult.Skipped(
            context = ProbeContext(key, null),
            recordedAt = Instant.EPOCH,
            reason = SkipReason.UNSUPPORTED,
            nextAllowedAt = null,
        )

        assertEquals(key, ProbeExecutionOutcome(result, null).key)
    }

    @Test
    fun networkSkipRequiresSnapshot() {
        val result = ProbeResult.Skipped(
            context = ProbeContext(key, network),
            recordedAt = Instant.EPOCH,
            reason = SkipReason.BUDGET,
            nextAllowedAt = null,
        )

        assertThrows(IllegalArgumentException::class.java) {
            ProbeExecutionOutcome(result, null)
        }
    }

    @Test
    fun onlyPreNetworkSkipReasonsMayOmitSnapshot() {
        val result = ProbeResult.Skipped(
            context = ProbeContext(key, null),
            recordedAt = Instant.EPOCH,
            reason = SkipReason.BUDGET,
            nextAllowedAt = null,
        )

        assertThrows(IllegalArgumentException::class.java) {
            ProbeExecutionOutcome(result, null)
        }
    }

    @Test
    fun endpointIdentityRequiresNormalizedHostAndExplicitPolicy() {
        val identity = ProbeEndpointIdentity(
            endpointKey = "2001:db8::1",
            infrastructureKey = "system-dns",
            admissionGroup = "test",
            approval = ProbeEndpointApproval.MANUAL_ONLY,
            allowedProtocols = setOf(ProbeProtocol.TCP),
            allowedTargets = setOf("2001:db8::1:443"),
            limits = ProbeEndpointLimits(minimumInterval = 300.seconds),
        )

        assertEquals("2001:db8::1", identity.endpointKey)

        listOf(
            "Example.com",
            "example.com:443",
            "2001:0db8::1",
            "foo..bar",
            "-host",
            "-1:2:3:4:5:6:7:8",
            "::-1",
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                identity.copy(endpointKey = invalid)
            }
        }
    }

    @Test
    fun hostNormalizationIsDeterministicWithoutDns() {
        assertEquals("example.com", normalizeHost("Example.COM."))
        assertEquals("xn--bcher-kva.example", normalizeHost("bücher.example"))
        assertEquals("2001:db8::1", normalizeHost("2001:0db8:0:0:0:0:0:1"))
        assertEquals("2001:db8::1", normalizeHost("2001:db8:0::1"))
        assertEquals("192.168.1.1", normalizeHost("192.168.1.1"))
        assertNull(normalizeHost("192.168.001.1"))
        assertNull(normalizeHost("256.1.1.1"))
        listOf(
            "foo..bar",
            "-host",
            "host-",
            "a".repeat(64) + ".example",
            "http://example.com",
            "user@example.com",
            "-1:2:3:4:5:6:7:8",
            "::-1",
            "::-fff",
            "::+1",
            "１:２:３:４:５:６:７:８",
        ).forEach { assertNull(it, normalizeHost(it)) }
    }

    @Test
    fun executionTargetRequiresAllowedProtocolAndConcreteTarget() {
        val identity = ProbeEndpointIdentity(
            endpointKey = "example.com",
            infrastructureKey = "example.com",
            admissionGroup = "test",
            approval = ProbeEndpointApproval.MANUAL_ONLY,
            allowedProtocols = setOf(ProbeProtocol.HTTPS),
            allowedTargets = setOf("https://example.com/"),
        )

        assertEquals(
            "https://example.com/",
            ProbeExecutionTarget(identity, ProbeProtocol.HTTPS, "https://example.com/").targetKey,
        )
        assertThrows(IllegalArgumentException::class.java) {
            ProbeExecutionTarget(identity, ProbeProtocol.HTTP, "https://example.com/")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProbeExecutionTarget(identity, ProbeProtocol.HTTPS, "https://other.example/")
        }
    }

    @Test
    fun attemptCarriesConcreteTargetProtocolAndRole() {
        val attempt = ProbeAttempt(
            targetKey = "https://example.com:443/",
            protocol = ProbeProtocol.HTTPS,
            role = ProbeAttemptRole.PRIMARY,
            endpointKey = "example.com",
            infrastructureKey = "example.com",
        )

        assertEquals("https://example.com:443/", attempt.targetKey)
        assertEquals(ProbeProtocol.HTTPS, attempt.protocol)
        assertEquals(ProbeAttemptRole.PRIMARY, attempt.role)
    }
}
