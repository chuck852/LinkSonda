package io.github.chuck852.linksonda.network

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One allowed grant. It is persisted next to the actual attempt for audit. */
data class AdmissionReservation(
    val id: String,
    val scopes: Set<String>,
    val createdAt: Instant,
    val committedAt: Instant? = null,
    val scopeId: String? = null,
    val seriesId: String? = null,
    val reservedPayloadBytes: Int = 0,
) {
    init { require(reservedPayloadBytes >= 0) }
}

data class AdmissionTransfer(
    val recordedAt: Instant,
    val sentBytes: Long?,
    val receivedBytes: Long?,
) {
    init {
        require(sentBytes == null || sentBytes >= 0)
        require(receivedBytes == null || receivedBytes >= 0)
    }
}

/**
 * Quota and cooldown state. [attempts] and [reservations] are separate on purpose: an attempt is
 * charged as soon as it is authorized, while the reservation remains a short-lived audit record.
 * A corrupted file is represented with [corrupted] and must never be treated as empty.
 */
data class AdmissionSnapshot(
    val attempts: Map<String, List<Instant>> = emptyMap(),
    val reservations: List<AdmissionReservation> = emptyList(),
    val cooldowns: Map<String, Instant> = emptyMap(),
    val corrupted: Boolean = false,
    val transfers: Map<String, AdmissionTransfer> = emptyMap(),
) {
    fun grantTimes(scope: String, since: Instant): List<Instant> {
        val actual = attempts[scope].orEmpty().filter { it > since }
        if (reservations.isEmpty()) return actual
        val preliminary = reservations
            .filter { it.committedAt == null && scope in it.scopes && it.createdAt > since }
            .map(AdmissionReservation::createdAt)
        return actual + preliminary
    }

    fun count(scope: String, since: Instant): Int = grantTimes(scope, since).size
}

data class AdmissionUpdate<T>(
    val snapshot: AdmissionSnapshot,
    val result: T,
)

interface AdmissionStore {
    suspend fun snapshot(): AdmissionSnapshot

    /** Runs one read-modify-write under the store lock; [transform] must be side-effect free. */
    suspend fun <T> update(transform: (AdmissionSnapshot) -> AdmissionUpdate<T>): T
}

class AdmissionStoreCorruptException(message: String) : IllegalStateException(message)

/**
 * App-scoped JSON file store. Every mutation serializes through one mutex and replaces the file
 * with an fsynced temp file, so restart or a killed process cannot expose a partially written
 * quota state. Structural scope keys are escaped to keep IPv6 and host colons unambiguous.
 */
class FileAdmissionStore(private val file: File) : AdmissionStore {
    private val mutex = Mutex()
    private var cached: AdmissionSnapshot? = null

    override suspend fun snapshot(): AdmissionSnapshot = mutex.withLock { loadLocked() }

    override suspend fun <T> update(transform: (AdmissionSnapshot) -> AdmissionUpdate<T>): T =
        mutex.withLock {
            val current = loadLocked()
            if (current.corrupted) {
                throw AdmissionStoreCorruptException("Admission store is corrupt: ${file.path}")
            }
            val update = transform(current)
            if (update.snapshot != current) {
                persistLocked(update.snapshot.copy(corrupted = false))
            }
            update.result
        }

    private fun loadLocked(): AdmissionSnapshot {
        cached?.let { return it }
        val loaded = readLocked()
        cached = loaded
        return loaded
    }

    private fun readLocked(): AdmissionSnapshot {
        if (!file.exists()) return AdmissionSnapshot()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return AdmissionSnapshot(corrupted = true)
        }
        if (text.isBlank()) return AdmissionSnapshot(corrupted = true)
        return try {
            val data = json.decodeFromString<AdmissionFile>(text)
            if (data.version !in 1..FORMAT_VERSION) {
                AdmissionSnapshot(corrupted = true)
            } else {
                AdmissionSnapshot(
                    attempts = data.attempts.mapValues { (_, values) ->
                        values.map(Instant::ofEpochMilli)
                    },
                    reservations = data.reservations.map { reservation ->
                        AdmissionReservation(
                            id = reservation.id,
                            scopes = reservation.scopes.toSet(),
                            createdAt = Instant.ofEpochMilli(reservation.createdAt),
                            committedAt = reservation.committedAt?.let(Instant::ofEpochMilli),
                            scopeId = reservation.scopeId,
                            seriesId = reservation.seriesId,
                            reservedPayloadBytes = reservation.reservedPayloadBytes,
                        )
                    },
                    cooldowns = data.cooldowns.mapValues { (_, until) ->
                        Instant.ofEpochMilli(until)
                    },
                    transfers = data.transfers.mapValues { (_, transfer) ->
                        AdmissionTransfer(
                            recordedAt = Instant.ofEpochMilli(transfer.recordedAt),
                            sentBytes = transfer.sentBytes,
                            receivedBytes = transfer.receivedBytes,
                        )
                    },
                )
            }
        } catch (_: Exception) {
            AdmissionSnapshot(corrupted = true)
        }
    }

    private fun persistLocked(snapshot: AdmissionSnapshot) {
        val data = AdmissionFile(
            version = FORMAT_VERSION,
            attempts = snapshot.attempts.mapValues { (_, values) ->
                values.map(Instant::toEpochMilli)
            },
            reservations = snapshot.reservations.map { reservation ->
                ReservationFile(
                    id = reservation.id,
                    scopes = reservation.scopes.toList(),
                    createdAt = reservation.createdAt.toEpochMilli(),
                    committedAt = reservation.committedAt?.toEpochMilli(),
                    scopeId = reservation.scopeId,
                    seriesId = reservation.seriesId,
                    reservedPayloadBytes = reservation.reservedPayloadBytes,
                )
            },
            cooldowns = snapshot.cooldowns.mapValues { (_, until) -> until.toEpochMilli() },
            transfers = snapshot.transfers.mapValues { (_, transfer) ->
                TransferFile(transfer.recordedAt.toEpochMilli(), transfer.sentBytes, transfer.receivedBytes)
            },
        )
        val parent = file.absoluteFile.parentFile
            ?: throw IOException("Admission store has no parent directory: ${file.path}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Cannot create admission store directory: ${parent.path}")
        }
        val temp = File(parent, "${file.name}.tmp")
        FileOutputStream(temp).use { output ->
            output.write(json.encodeToString(data).toByteArray(Charsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (temp.exists() && !temp.delete()) {
                temp.deleteOnExit()
            }
        }
        cached = snapshot
    }

    @Serializable
    private data class AdmissionFile(
        val version: Int,
        val attempts: Map<String, List<Long>>,
        val reservations: List<ReservationFile>,
        val cooldowns: Map<String, Long>,
        val transfers: Map<String, TransferFile> = emptyMap(),
    )

    @Serializable
    private data class ReservationFile(
        val id: String,
        val scopes: List<String>,
        val createdAt: Long,
        val committedAt: Long? = null,
        val scopeId: String? = null,
        val seriesId: String? = null,
        val reservedPayloadBytes: Int = 0,
    )

    @Serializable
    private data class TransferFile(
        val recordedAt: Long,
        val sentBytes: Long? = null,
        val receivedBytes: Long? = null,
    )

    private companion object {
        const val FORMAT_VERSION = 2
        val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = false
        }
    }
}

internal const val GLOBAL_ADMISSION_SCOPE = "global:"

internal fun groupAdmissionScope(group: String): String = "group:${escapeAdmissionKey(group)}"

internal fun endpointAdmissionScope(endpoint: String): String = "endpoint:${escapeAdmissionKey(endpoint)}"

/**
 * Percent-escapes everything outside a small host-safe alphabet, including `%` and `:`. The
 * structural prefix therefore stays unambiguous for IPv6 literals and `user:<host>` groups.
 */
internal fun escapeAdmissionKey(value: String): String {
    val hex = "0123456789ABCDEF"
    return buildString(value.length) {
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val code = byte.toInt() and 0xFF
            val char = code.toChar()
            if (
                char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' ||
                char == '-' || char == '.' || char == '_'
            ) {
                append(char)
            } else {
                append('%')
                append(hex[code ushr 4])
                append(hex[code and 0x0F])
            }
        }
    }
}
