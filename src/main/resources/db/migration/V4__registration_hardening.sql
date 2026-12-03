-- =============================================================================
-- F2LiveScoring - V4 Registration & Participant Constraints Hardening
-- Compatible with both H2 PostgreSQL mode and PostgreSQL
-- =============================================================================

ALTER TABLE participant ADD CONSTRAINT uq_participant_division_bib UNIQUE (division_id, bib_number);

DROP INDEX IF EXISTS idx_participant_checkin;
