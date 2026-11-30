package io.github.chuck852.linksonda.network

import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdmissionStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun file(name: String = "admission.json"): File =
        File(temporary.newFolder(), name)

    @Test
    fun missingFileIsAnEmptyNonCorruptStore() = runBlocking {
        val store = FileAdmissionStore(file())
        val snapshot = store.snapshot()
        assertFalse(snapshot.corrupted)
        assertTrue(snapshot.attempts.isEmpty())
        assertTrue(snapshot.reservations.isEmpty())
        assertTrue(snapshot.cooldowns.isEmpty())
    }

    @Test
    fun updatePersistsAttemptsReservationsAndCooldownsAcrossInstances() = runBlocking {
        val path = file()
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val group = groupAdmissionScope("user:2001:db8::1")
        val endpoint = endpointAdmissionScope("2001:db8::1")
        val store = FileAdmissionStore(path)

        store.update { snapshot ->
            AdmissionUpdate(
                snapshot.copy(
                    attempts = mapOf(group to listOf(now), endpoint to listOf(now)),
                    reservations = listOf(
                        AdmissionReservation("reservation-1", setOf(group, endpoint), now, now),
                    ),
                    cooldowns = mapOf(group to now.plusSeconds(3_600)),
                ),
                Unit,
            )
        }

        val text = path.readText()
        assertTrue(text.contains("group:user%3A2001%3Adb8%3A%3A1"))
        assertTrue(text.contains("endpoint:2001%3Adb8%3A%3A1"))
        assertFalse(text.contains("group:user:2001:db8::1"))
        assertFalse(File(path.parentFile, "${path.name}.tmp").exists())

        val restarted = FileAdmissionStore(path).snapshot()
        assertFalse(restarted.corrupted)
        assertEquals(listOf(now), restarted.attempts[group])
        assertEquals(listOf(now), restarted.attempts[endpoint])
        assertEquals(now.plusSeconds(3_600), restarted.cooldowns[group])
        assertEquals(1, restarted.reservations.size)
        assertEquals("reservation-1", restarted.reservations.single().id)
    }

    @Test
    fun garbageFileFailsClosedWithoutBeingResetOrRewritten() = runBlocking {
        val path = file()
        path.writeText("{ definitely not json")
        val store = FileAdmissionStore(path)

        assertTrue(store.snapshot().corrupted)
        assertThrows(AdmissionStoreCorruptException::class.java) {
            runBlocking {
                store.update { snapshot -> AdmissionUpdate(snapshot, Unit) }
            }
        }
        assertEquals("{ definitely not json", path.readText())
    }

    @Test
    fun versionOneKeepsItsChargesAndCooldownWhenTheLedgerIsUpdated() = runBlocking {
        val path = file()
        val epoch = Instant.parse("2026-11-30T09:00:00Z")
        val now = epoch.toEpochMilli()
        val until = epoch.plusSeconds(300).toEpochMilli()
        path.writeText(
            """{"version":1,"attempts":{"global:":[$now]},"reservations":[{"id":"legacy","scopes":["global:"],"createdAt":$now,"committedAt":$now}],"cooldowns":{"global:":$until}}""",
        )
        val ledger = FileAdmissionStore(path)
        val before = ledger.snapshot()
        assertFalse(before.corrupted)
        assertEquals(1, before.count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
        assertEquals(null, before.reservations.single().scopeId)
        assertEquals(before.cooldowns[GLOBAL_ADMISSION_SCOPE], epoch.plusSeconds(300))

        ledger.update { state ->
            AdmissionUpdate(state.copy(transfers = mapOf("test" to AdmissionTransfer(epoch, 16, 128))), Unit)
        }
        val reopened = FileAdmissionStore(path).snapshot()
        assertEquals(before.attempts, reopened.attempts)
        assertEquals(before.reservations, reopened.reservations)
        assertEquals(before.cooldowns, reopened.cooldowns)
        assertEquals(128L, reopened.transfers.getValue("test").receivedBytes)
    }

    @Test
    fun parseableButIncompleteFileIsAlsoCorrupt() = runBlocking {
        val path = file()
        path.writeText("{}")
        val store = FileAdmissionStore(path)

        assertTrue(store.snapshot().corrupted)
        assertThrows(AdmissionStoreCorruptException::class.java) {
            runBlocking {
                store.update { snapshot -> AdmissionUpdate(snapshot, Unit) }
            }
        }
        assertEquals("{}", path.readText())
    }

    @Test
    fun unknownFormatVersionIsCorrupt() = runBlocking {
        val path = file()
        path.writeText(
            """{"version":99,"attempts":{},"reservations":[],"cooldowns":{}}""",
        )
        val store = FileAdmissionStore(path)

        assertTrue(store.snapshot().corrupted)
        assertThrows(AdmissionStoreCorruptException::class.java) {
            runBlocking {
                store.update { snapshot -> AdmissionUpdate(snapshot, Unit) }
            }
        }
        assertTrue(path.readText().contains("\"version\":99"))
    }
}
