-- Inspect one 8x8 server-map cell in the saved PostgreSQL checkpoint.
-- psql <connection options> -v server_id=1 -v cell_x=89 -v cell_y=248 -f tools/inspect_postgres_chunk_cell.sql
-- Square records come from matching native revisions. Newer mutation overlays
-- are counted separately and are outside the checkpoint size measurements.
\set ON_ERROR_STOP on
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '8s';
SET LOCAL lock_timeout = '1s';

SELECT count(*) AS native_chunks,
       count(*) FILTER (WHERE b.revision = c.revision) AS matching_baselines,
       round(sum(octet_length(c.payload)) / 1048576.0, 2) AS native_mib,
       (SELECT count(*)
        FROM apocbr_world.chunk_square_mutations m
        JOIN apocbr_world.chunk_square_baselines mb USING (dataset, wx, wy)
        JOIN apocbr_world.map_chunks mc USING (dataset, wx, wy)
        JOIN apocbr_world.chunk_datasets md USING (dataset)
        WHERE md.server_id = :'server_id'::integer
          AND m.wx BETWEEN :'cell_x'::integer * 8 AND :'cell_x'::integer * 8 + 7
          AND m.wy BETWEEN :'cell_y'::integer * 8 AND :'cell_y'::integer * 8 + 7
          AND mb.revision = mc.revision AND m.captured_order > mb.captured_order) AS newer_overlays
FROM apocbr_world.map_chunks c
JOIN apocbr_world.chunk_datasets d USING (dataset)
LEFT JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy)
WHERE d.server_id = :'server_id'::integer
  AND c.wx BETWEEN :'cell_x'::integer * 8 AND :'cell_x'::integer * 8 + 7
  AND c.wy BETWEEN :'cell_y'::integer * 8 AND :'cell_y'::integer * 8 + 7;

WITH squares AS MATERIALIZED (
    SELECT wx, wy, r.slot, r.slot % 64 - 32 AS z,
           octet_length(r.payload) AS native_bytes, pg_column_size(r.payload) AS stored_value_bytes,
           position(convert_to('aparosa_BD_record', 'UTF8') IN r.payload) > 0 AS basement_key_found,
           CASE WHEN octet_length(r.payload) > 65536 THEN sha256(r.payload) END AS heavy_fingerprint
    FROM apocbr_world.chunk_square_base_records r
    JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy)
    JOIN apocbr_world.map_chunks c USING (dataset, wx, wy)
    JOIN apocbr_world.chunk_datasets d USING (dataset)
    WHERE d.server_id = :'server_id'::integer AND b.revision = c.revision
      AND wx BETWEEN :'cell_x'::integer * 8 AND :'cell_x'::integer * 8 + 7
      AND wy BETWEEN :'cell_y'::integer * 8 AND :'cell_y'::integer * 8 + 7
), tiles AS (
    SELECT *, wx * 8 + slot / 512 AS x, wy * 8 + (slot / 64) % 8 AS y,
           CASE WHEN heavy_fingerprint IS NOT NULL
                THEN count(*) OVER (PARTITION BY heavy_fingerprint) END AS identical_heavy_records
    FROM squares
)
SELECT CASE WHEN grouping(x) = 1 THEN 'level' ELSE 'tile' END AS scope,
       x, y, z, count(*) AS squares, sum(native_bytes) AS native_bytes,
       sum(stored_value_bytes) AS stored_value_bytes,
       count(*) FILTER (WHERE basement_key_found) AS basement_key_matches,
       CASE WHEN grouping(x) = 0 THEN max(identical_heavy_records) END AS identical_heavy_records
FROM tiles
GROUP BY GROUPING SETS ((z), (x, y, z))
ORDER BY grouping(x) DESC, sum(native_bytes) DESC, z, x, y
LIMIT 32;

ROLLBACK;
