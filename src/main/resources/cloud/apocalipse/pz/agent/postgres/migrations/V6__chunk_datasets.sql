CREATE TABLE apocbr_world.chunk_datasets (
    dataset text PRIMARY KEY,
    server_id integer NOT NULL REFERENCES player_rel.server(id),
    save_key text NOT NULL CHECK (char_length(save_key) BETWEEN 1 AND 128),
    UNIQUE (server_id, save_key)
);

-- Existing experimental datasets have no recorded owner. Add their bindings
-- explicitly before validating these constraints or reusing their rows.
ALTER TABLE apocbr_world.map_chunks ADD CONSTRAINT map_chunks_dataset_fk
    FOREIGN KEY (dataset) REFERENCES apocbr_world.chunk_datasets(dataset) NOT VALID;
ALTER TABLE apocbr_world.chunk_object_mutations ADD CONSTRAINT chunk_object_mutations_dataset_fk
    FOREIGN KEY (dataset) REFERENCES apocbr_world.chunk_datasets(dataset) NOT VALID;
ALTER TABLE apocbr_world.chunk_square_mutations ADD CONSTRAINT chunk_square_mutations_dataset_fk
    FOREIGN KEY (dataset) REFERENCES apocbr_world.chunk_datasets(dataset) NOT VALID;
