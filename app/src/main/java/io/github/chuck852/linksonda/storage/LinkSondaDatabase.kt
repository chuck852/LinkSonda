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
    ],
    version = 2,
    exportSchema = true,
)
@TypeConverters(StorageConverters::class)
abstract class LinkSondaDatabase : RoomDatabase() {
    abstract fun probeConfigDao(): ProbeConfigDao
    abstract fun profileDao(): ProfileDao
    abstract fun networkSnapshotDao(): NetworkSnapshotDao
    abstract fun probeResultDao(): ProbeResultDao
    abstract fun incidentDao(): IncidentDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE profile_probes ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")
            }
        }
    }
}
