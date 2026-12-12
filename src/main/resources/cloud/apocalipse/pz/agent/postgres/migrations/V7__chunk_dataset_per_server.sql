-- Keep existing dataset keys. Multiple legacy bindings for a single server
-- must be reconciled by the operator before migrating.
ALTER TABLE apocbr_world.chunk_datasets
    ADD CONSTRAINT chunk_datasets_server_id_key UNIQUE (server_id),
    DROP COLUMN save_key;
