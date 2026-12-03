-- Change announcement.target_division_id FK from ON DELETE SET NULL to ON DELETE CASCADE
-- so deleting a division removes division-specific announcements rather than promoting them
-- to global (target_division_id IS NULL) announcements.
-- Uses a column swap because V1__init_schema.sql created the FK without an explicit constraint name
-- (H2 and PostgreSQL auto-generate different constraint names).
ALTER TABLE announcement ADD COLUMN target_division_id_new BIGINT;
UPDATE announcement SET target_division_id_new = target_division_id;
ALTER TABLE announcement DROP COLUMN target_division_id;
ALTER TABLE announcement RENAME COLUMN target_division_id_new TO target_division_id;
ALTER TABLE announcement
    ADD CONSTRAINT fk_announcement_target_division
    FOREIGN KEY (target_division_id) REFERENCES division(id) ON DELETE CASCADE;
