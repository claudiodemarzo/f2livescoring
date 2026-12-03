-- =============================================================================
-- F2LiveScoring - V6 Case-Insensitive Unique Constraints
-- Compatible with both H2 PostgreSQL mode and PostgreSQL
-- =============================================================================

ALTER TABLE division ADD COLUMN normalized_name VARCHAR(150);
UPDATE division SET normalized_name = LOWER(TRIM(name));
ALTER TABLE division ALTER COLUMN normalized_name SET NOT NULL;
ALTER TABLE division ADD CONSTRAINT uq_division_normalized_name UNIQUE (normalized_name);

ALTER TABLE movement ADD COLUMN normalized_name VARCHAR(150);
UPDATE movement SET normalized_name = LOWER(TRIM(name));
ALTER TABLE movement ALTER COLUMN normalized_name SET NOT NULL;
ALTER TABLE movement ADD CONSTRAINT uq_movement_normalized_name UNIQUE (normalized_name);

ALTER TABLE custom_registration_field ADD COLUMN normalized_field_key VARCHAR(100);
UPDATE custom_registration_field SET normalized_field_key = LOWER(TRIM(field_key));
ALTER TABLE custom_registration_field ALTER COLUMN normalized_field_key SET NOT NULL;
ALTER TABLE custom_registration_field ADD CONSTRAINT uq_custom_field_normalized_key UNIQUE (normalized_field_key);
