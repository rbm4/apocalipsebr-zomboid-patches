CREATE SEQUENCE apocbr_world.chunk_capture_epoch MAXVALUE 8388607;

ALTER TABLE apocbr_world.chunk_square_baselines
    ADD COLUMN captured_order bigint NOT NULL DEFAULT 0;

ALTER TABLE apocbr_world.chunk_square_mutations
    ADD COLUMN captured_order bigint NOT NULL DEFAULT 0;
