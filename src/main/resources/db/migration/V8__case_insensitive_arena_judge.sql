-- =============================================================================
-- F2LiveScoring - V8 Case-Insensitive Unique Constraints for Arena & Judge
-- Compatible with both H2 PostgreSQL mode and PostgreSQL
-- =============================================================================

ALTER TABLE arena ADD COLUMN normalized_name VARCHAR(150);
UPDATE arena SET normalized_name = LOWER(TRIM(name));
ALTER TABLE arena ALTER COLUMN normalized_name SET NOT NULL;
ALTER TABLE arena ADD CONSTRAINT uq_arena_normalized_name UNIQUE (normalized_name);

ALTER TABLE judge ADD COLUMN normalized_code VARCHAR(64);
UPDATE judge SET normalized_code = LOWER(TRIM(code));
ALTER TABLE judge ALTER COLUMN normalized_code SET NOT NULL;
ALTER TABLE judge ADD CONSTRAINT uq_judge_normalized_code UNIQUE (normalized_code);
