ALTER TABLE apocbr_world.map_chunks ADD COLUMN revision bigint NOT NULL DEFAULT 1;

CREATE FUNCTION apocbr_world.advance_map_chunk_revision() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.payload IS DISTINCT FROM OLD.payload THEN
        NEW.revision := OLD.revision + 1;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER map_chunk_revision
BEFORE UPDATE OF payload ON apocbr_world.map_chunks
FOR EACH ROW EXECUTE FUNCTION apocbr_world.advance_map_chunk_revision();

CREATE TABLE apocbr_world.chunk_square_baselines (
    dataset text NOT NULL,
    wx integer NOT NULL,
    wy integer NOT NULL,
    revision bigint NOT NULL,
    prefix bytea NOT NULL,
    suffix bytea NOT NULL,
    PRIMARY KEY (dataset, wx, wy),
    FOREIGN KEY (dataset, wx, wy) REFERENCES apocbr_world.map_chunks ON DELETE CASCADE
);

CREATE TABLE apocbr_world.chunk_square_base_records (
    dataset text NOT NULL,
    wx integer NOT NULL,
    wy integer NOT NULL,
    slot integer NOT NULL CHECK (slot BETWEEN 0 AND 4095),
    payload bytea NOT NULL CHECK (octet_length(payload) > 0),
    PRIMARY KEY (dataset, wx, wy, slot),
    FOREIGN KEY (dataset, wx, wy) REFERENCES apocbr_world.chunk_square_baselines ON DELETE CASCADE
);
