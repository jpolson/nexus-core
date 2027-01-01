package dev.jpolson.nexuscore.core.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        SessionEntity::class,
        ContextBlockEntity::class,
        ToolPayloadEntity::class,
        DagNodeEntity::class,
        McpServerConfigEntity::class,
        FirewallRuleEntity::class,
        AutomationTriggerEntity::class,
        AuditLogEntity::class,
        MemoryNodeEntity::class,
        MemoryEdgeEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class NexusDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun contextBlockDao(): ContextBlockDao
    abstract fun toolPayloadDao(): ToolPayloadDao
    abstract fun dagNodeDao(): DagNodeDao
    abstract fun mcpServerConfigDao(): McpServerConfigDao
    abstract fun firewallRuleDao(): FirewallRuleDao
    abstract fun automationTriggerDao(): AutomationTriggerDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun memoryDao(): MemoryDao

    companion object {
        const val DB_NAME = "nexus_core_v1.db"

        @Volatile
        private var INSTANCE: NexusDatabase? = null

        fun getInstance(context: Context): NexusDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext ?: context,
                    NexusDatabase::class.java,
                    DB_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
