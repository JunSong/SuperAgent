-- External document sync is removed: external bases are searched live, each with the person's own authorisation.
-- Remove documents that were copied into the built-in knowledge index, plus the sync selection and state.
DELETE FROM knowledge_embedding
  WHERE chunk_id IN (SELECT id FROM knowledge_chunk WHERE source_type = 'document');
DELETE FROM knowledge_chunk WHERE source_type = 'document';
DELETE FROM knowledge_source WHERE source_type = 'document';
DELETE FROM system_setting WHERE setting_key IN ('knowledge.doc-sync', 'knowledge.doc-sync.state');
