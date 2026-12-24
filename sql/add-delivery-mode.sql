-- Run once on existing Oracle installations before deploying the updated application.
ALTER TABLE zmm_mm_campaign ADD (
    throttle_enabled NUMBER(1) DEFAULT 1 NOT NULL CHECK (throttle_enabled IN (0, 1))
);
