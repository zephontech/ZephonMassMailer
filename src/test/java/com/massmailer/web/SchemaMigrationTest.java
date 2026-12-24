package com.massmailer.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class SchemaMigrationTest {
    @Test
    void preservesExistingRowsAndSupportsRestart() {
        try (var ds = new SingleConnectionDataSource("jdbc:h2:mem:upgrade;MODE=Oracle", "sa", "", true)) {
            var jdbc = new JdbcTemplate(ds);
            var schema = new MassMailerSchemaInitializer(jdbc, true);
            schema.initialize();
            jdbc.update("INSERT INTO zmm_mm_campaign (title,subject,html,status,created_at) VALUES ('A','B','C','PAUSED',1)");
            jdbc.execute("ALTER TABLE zmm_mm_campaign DROP COLUMN throttle_enabled");
            jdbc.update("INSERT INTO zmm_mm_recipient (campaign_id,email,status) VALUES (1,'a@example.test','PENDING')");
            jdbc.update("INSERT INTO zmm_mm_send_attempt (campaign_id,attempted_at) VALUES (1,1)");
            jdbc.update("UPDATE zmm_mm_instance SET updated_at=42");
            for (String suffix : java.util.List.of("campaign", "recipient", "send_attempt", "instance")) {
                jdbc.execute("ALTER TABLE zmm_mm_" + suffix + " RENAME TO amps_mm_" + suffix);
            }
            jdbc.execute("ALTER INDEX zmm_mm_campaign_status_idx RENAME TO amps_mm_campaign_status_idx");
            jdbc.execute("CREATE TABLE zmm_mm_instance (id INT)");
            assertThatThrownBy(schema::initialize).isInstanceOf(IllegalStateException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM amps_mm_campaign", Integer.class)).isOne();
            jdbc.execute("DROP TABLE zmm_mm_instance");
            schema.initialize();
            schema.initialize();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM zmm_mm_campaign c
                    JOIN zmm_mm_recipient r ON r.campaign_id=c.id
                    JOIN zmm_mm_send_attempt a ON a.campaign_id=c.id
                    WHERE c.throttle_enabled=1 AND c.status='PAUSED' AND r.status='PENDING'
                    """, Integer.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT updated_at FROM zmm_mm_instance", Integer.class)).isEqualTo(42);
        }
    }
}
