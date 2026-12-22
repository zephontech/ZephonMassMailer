-- Oracle upgrade for the previous four-table schema. Stop all workers and back up first.
-- Run as the schema owner in SQL*Plus or SQLcl. Oracle commits each DDL statement.
WHENEVER SQLERROR EXIT FAILURE
DECLARE
    old_count NUMBER;
    new_count NUMBER;
BEGIN
    SELECT COUNT(*) INTO old_count FROM user_tables
    WHERE table_name IN ('AMPS_MM_CAMPAIGN', 'AMPS_MM_RECIPIENT', 'AMPS_MM_SEND_ATTEMPT', 'AMPS_MM_INSTANCE');
    SELECT COUNT(*) INTO new_count FROM user_tables
    WHERE table_name IN ('ZMM_MM_CAMPAIGN', 'ZMM_MM_RECIPIENT', 'ZMM_MM_SEND_ATTEMPT', 'ZMM_MM_INSTANCE');
    IF old_count <> 4 OR new_count <> 0 THEN
        RAISE_APPLICATION_ERROR(-20001, 'Expected four legacy tables and no destination tables.');
    END IF;
END;
/
ALTER TABLE amps_mm_campaign RENAME TO zmm_mm_campaign;
ALTER TABLE amps_mm_recipient RENAME TO zmm_mm_recipient;
ALTER TABLE amps_mm_send_attempt RENAME TO zmm_mm_send_attempt;
ALTER TABLE amps_mm_instance RENAME TO zmm_mm_instance;

-- Rename existing named constraints and indexes from the original install.
BEGIN
    FOR c IN (SELECT table_name, constraint_name FROM user_constraints
              WHERE table_name IN ('ZMM_MM_CAMPAIGN', 'ZMM_MM_RECIPIENT', 'ZMM_MM_SEND_ATTEMPT', 'ZMM_MM_INSTANCE')
              AND REGEXP_LIKE(constraint_name, '^AMPS_MM_[A-Z_]+$')) LOOP
        EXECUTE IMMEDIATE 'ALTER TABLE ' || c.table_name || ' RENAME CONSTRAINT ' ||
            c.constraint_name || ' TO ZMM_' || SUBSTR(c.constraint_name, 6);
    END LOOP;
    FOR i IN (SELECT index_name FROM user_indexes
              WHERE table_name IN ('ZMM_MM_CAMPAIGN', 'ZMM_MM_RECIPIENT', 'ZMM_MM_SEND_ATTEMPT', 'ZMM_MM_INSTANCE')
              AND REGEXP_LIKE(index_name, '^AMPS_MM_[A-Z_]+$')) LOOP
        EXECUTE IMMEDIATE 'ALTER INDEX ' || i.index_name || ' RENAME TO ZMM_' || SUBSTR(i.index_name, 6);
    END LOOP;
END;
/
