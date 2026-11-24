package io.rendergrid.server.integration;

import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class OutputPrefixMigrationIntegrationTest {
    @Test void preservesExistingJobWhileUpgradingFromV13() throws Exception {
        String schema = "rg_prefix_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("TEST_DB_URL"), user = System.getenv("TEST_DB_USERNAME"), password = System.getenv("TEST_DB_PASSWORD");
        try (var connection = DriverManager.getConnection(url, user, password); var statement = connection.createStatement()) {
            try {
                Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).target("13").load().migrate();
                statement.execute("SET search_path TO " + schema);
                statement.execute("INSERT INTO project(id,name,archive_path,created_at) VALUES (1,'old','old/archive.zip',now())");
                statement.execute("INSERT INTO job(id,project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES (1,1,'main.blend','Scene',-1,1,'PENDING',now())");
                Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate();
                try (var row = statement.executeQuery("SELECT output_prefix,scene_name,start_frame,end_frame FROM job WHERE id=1")) {
                    assertTrue(row.next()); assertNull(row.getString(1)); assertEquals("Scene", row.getString(2));
                    assertEquals(-1, row.getInt(3)); assertEquals(1, row.getInt(4));
                }
            } finally { statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"); }
        }
    }
}
