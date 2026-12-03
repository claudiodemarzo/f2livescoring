-- =============================================================================
-- F2LiveScoring - V3 Scoring, Appeals & Workouts Hardening
-- Compatible with both H2 PostgreSQL mode and PostgreSQL
-- =============================================================================

ALTER TABLE score ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE score ADD COLUMN pre_appeal_status VARCHAR(32);

ALTER TABLE appeal ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE workout ADD CONSTRAINT uq_workout_division_event UNIQUE (division_id, event_number);
