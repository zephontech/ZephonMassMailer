-- =============================================================================
-- Upgrade script if initial amps-massmailer-ddl.sql was already executed
-- Run in the Zephon campaign schema.
-- =============================================================================

ALTER TABLE amps_mm_campaign ADD (
    max_per_hour NUMBER(10) DEFAULT 600 NOT NULL,
    max_per_day  NUMBER(10) DEFAULT 100 NOT NULL
);

ALTER TABLE amps_mm_send_attempt ADD (
    campaign_id NUMBER(19)
);

CREATE INDEX amps_mm_send_attempt_camp_idx
    ON amps_mm_send_attempt (campaign_id, attempted_at);

