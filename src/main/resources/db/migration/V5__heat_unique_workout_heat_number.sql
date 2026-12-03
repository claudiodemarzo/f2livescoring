-- Enforce unique heat numbers per workout (compatible with H2 PostgreSQL mode & PostgreSQL)
ALTER TABLE heat
    ADD CONSTRAINT uq_heat_workout_number UNIQUE (workout_id, heat_number);
