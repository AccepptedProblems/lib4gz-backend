package com.example.lib4gz

import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import javax.sql.DataSource

/**
 * After every migration, each table of the schema has row level security on, not forced and with no
 * policy, and the schema holds no view, materialized view or foreign table, so nothing a later migration
 * adds is left open to the database's web interface. Runs only inside the migration check, and only when
 * the resolved datasource is on localhost. See `Lib4gzApplicationTests`.
 */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
class RowLevelSecurityDatabaseTest {

    @MockitoBean
    private lateinit var registrationCleanupJob: RegistrationCleanupJob

    @MockitoBean
    private lateinit var attachmentSweepJob: AttachmentSweepJob

    @MockitoBean
    private lateinit var boardAttachmentSweepJob: BoardAttachmentSweepJob

    @MockitoBean
    private lateinit var refreshTokenCleanupJob: RefreshTokenCleanupJob

    @MockitoBean
    private lateinit var inboxCleanupJob: InboxCleanupJob

    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun onlyOnThisMachine() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
    }

    @Test
    fun `every table of the schema has row level security on, not forced`() {
        val tables = jdbc.queryForList(
            "SELECT c.relname AS name, c.relrowsecurity AS on, c.relforcerowsecurity AS forced " +
                "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p') ORDER BY c.relname"
        )
        val names = tables.map { it["name"] as String }
        assertTrue(names.containsAll(listOf("users", "race_results", "game_wallets", "flyway_schema_history")), "tables seen: $names")

        assertEquals(emptyList<String>(), tables.filter { it["on"] != true }.map { it["name"] }, "row level security off")
        assertEquals(emptyList<String>(), tables.filter { it["forced"] == true }.map { it["name"] }, "row level security forced")
    }

    @Test
    fun `no table of the schema carries a policy`() {
        val withPolicy = jdbc.queryForList(
            "SELECT DISTINCT c.relname FROM pg_policy p JOIN pg_class c ON c.oid = p.polrelid " +
                "JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = current_schema() ORDER BY 1",
            String::class.java
        )
        assertEquals(emptyList<String>(), withPolicy, "a policy decides who reaches these tables. $DELIBERATE")
    }

    @Test
    fun `the schema holds no view, materialized view or foreign table`() {
        val notTables = jdbc.queryForList(
            "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = current_schema() AND c.relkind IN ('v', 'm', 'f') ORDER BY 1",
            String::class.java
        )
        assertEquals(emptyList<String>(), notTables, "row level security does not cover these, and one owned by the tables' owner reads past it. $DELIBERATE")
    }

    private companion object {
        const val DELIBERATE = "A deliberate one needs this test changed on purpose."
    }
}
