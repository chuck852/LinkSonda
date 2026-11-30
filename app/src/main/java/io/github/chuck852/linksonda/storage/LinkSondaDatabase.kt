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
        CompositeRunEntity::class,
    ],
    version = 6,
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
    internal abstract fun compositeRunDao(): CompositeRunDao

    companion object {
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profiles ADD COLUMN template_link TEXT")
                db.execSQL("ALTER TABLE profile_probes ADD COLUMN extended INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS composite_runs (" +
                        "id TEXT NOT NULL PRIMARY KEY, profile_id TEXT NOT NULL, origin TEXT NOT NULL, " +
                        "started_at INTEGER NOT NULL, state TEXT NOT NULL, record TEXT NOT NULL)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_composite_runs_profile_id_started_at " +
                        "ON composite_runs (profile_id, started_at)",
                )
            }
        }
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profile_probes ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE probe_results ADD COLUMN diagnostic_session_id TEXT")
                db.execSQL("ALTER TABLE probe_results ADD COLUMN measurement_origin TEXT")
                db.execSQL("ALTER TABLE probe_results ADD COLUMN measurement_point_id TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_probe_results_diagnostic_session_id_measurement_origin_measurement_point_id` " +
                        "ON `probe_results` (`diagnostic_session_id`, `measurement_origin`, `measurement_point_id`)",
                )
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profile_probes ADD COLUMN network_control INTEGER NOT NULL DEFAULT 0")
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
