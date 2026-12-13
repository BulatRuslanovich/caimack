ALTER TABLE track_embeddings ADD COLUMN radio_sections real[];
ALTER TABLE track_embeddings ALTER COLUMN radio_sections SET STORAGE EXTERNAL;
