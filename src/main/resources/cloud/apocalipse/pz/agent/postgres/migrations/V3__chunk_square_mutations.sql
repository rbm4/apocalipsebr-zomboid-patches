CREATE TABLE apocbr_world.chunk_square_mutations (
    dataset text NOT NULL,
    x integer NOT NULL,
    y integer NOT NULL,
    z integer NOT NULL,
    wx integer GENERATED ALWAYS AS (x >> 3) STORED,
    wy integer GENERATED ALWAYS AS (y >> 3) STORED,
    payload bytea,
    PRIMARY KEY (dataset, wx, wy, x, y, z),
    CHECK (payload IS NULL OR octet_length(payload) BETWEEN 1 AND 262144)
)
