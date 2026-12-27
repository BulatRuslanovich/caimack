-- The analysis worker regenerates missing embeddings when MERT is enabled.
DELETE FROM track_embeddings WHERE strategy = 'mert_5240c270_5s_final_mean_v1';
