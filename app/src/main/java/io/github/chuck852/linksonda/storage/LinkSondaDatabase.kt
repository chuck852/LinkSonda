package io.github.chuck852.linksonda.storage

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ProbeConfigEntity::class,
        ProfileEntity::class,
        ProfileProbeEntity::class,
        ProbeGroupEntity::class,
        ProbeGroupMemberEntity::class,
        NetworkSnapshotEntity::class,
        ProbeResultEntity::class,
        IncidentEntity::class,
        ProbeStatusEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
@TypeConverters(StorageConverters::class)
abstract class LinkSondaDatabase : RoomDatabase() {
    abstract fun probeConfigDao(): ProbeConfigDao
    abstract fun profileDao(): ProfileDao
    abstract fun networkSnapshotDao(): NetworkSnapshotDao
    abstract fun probeResultDao(): ProbeResultDao
    abstract fun incidentDao(): IncidentDao
    internal abstract fun probeStatusDao(): ProbeStatusDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profile_probes ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profile_probes ADD COLUMN status_epoch TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS probe_status (" +
                        "profile_id TEXT NOT NULL, probe_id TEXT NOT NULL, revision INTEGER NOT NULL, " +
                        "status_epoch TEXT NOT NULL, session_id TEXT NOT NULL, network_id TEXT NOT NULL, " +
                        "confirmed TEXT NOT NULL, evidence_at TEXT, failures INTEGER NOT NULL, " +
                        "successes INTEGER NOT NULL, sequence INTEGER NOT NULL, completed_id INTEGER, " +
                        "skipped_id INTEGER, PRIMARY KEY(profile_id, probe_id))",
                )
            }
        }
    }
}
