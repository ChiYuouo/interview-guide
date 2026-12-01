ALTER TABLE llm_global_setting
  ADD COLUMN embedding_epoch bigint NOT NULL DEFAULT 0,
  ADD COLUMN pending_embedding_provider varchar(64),
  ADD COLUMN embedding_rebuild_failed boolean NOT NULL DEFAULT false,
  ADD COLUMN embedding_lease uuid,
  ADD COLUMN embedding_lease_until timestamptz;

CREATE FUNCTION embedding_profile(p llm_provider_config) RETURNS jsonb
LANGUAGE sql STABLE AS $$
  SELECT jsonb_build_object('provider', p.id, 'endpoint', p.base_url,
    'model', p.embedding_model, 'dimensions', coalesce(p.embedding_dimensions, 1024))
$$;

CREATE FUNCTION vector_owner_user_id(meta jsonb) RETURNS bigint
LANGUAGE sql STABLE AS $$
  SELECT COALESCE(
    CASE WHEN (meta->>'user_id') ~ '^[0-9]+$' THEN (meta->>'user_id')::bigint END,
    (SELECT kb.user_id FROM knowledge_bases kb
      WHERE kb.id::text = COALESCE(
        NULLIF(meta->>'kb_target_id', ''),
        NULLIF(meta->>'source_kb_id', ''),
        NULLIF(meta->>'kb_id', ''))),
    1
  )
$$;

-- Legacy indexes have no historical identity. Adopt each owner's configured provider at upgrade.
UPDATE vector_store v SET metadata = (coalesce(v.metadata::jsonb, '{}') ||
  jsonb_build_object('embedding_profile', embedding_profile(p)))::json
FROM llm_global_setting s
JOIN llm_provider_config p ON p.user_id = s.user_id AND p.id = s.default_embedding_provider_id
WHERE s.user_id = vector_owner_user_id(v.metadata::jsonb);

CREATE TABLE embedding_index_copy (
  profile jsonb NOT NULL,
  chunk_id uuid NOT NULL REFERENCES vector_store(id) ON DELETE CASCADE,
  embedding vector(1024) NOT NULL,
  PRIMARY KEY (profile, chunk_id)
);
CREATE INDEX embedding_index_copy_chunk ON embedding_index_copy(chunk_id);

-- Serialize the actual database insert with publication, after the external embedding call.
CREATE FUNCTION guard_embedding_write() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE active jsonb;
DECLARE provider_id text;
DECLARE owner_id bigint;
BEGIN
  owner_id := vector_owner_user_id(NEW.metadata::jsonb);
  SELECT default_embedding_provider_id INTO provider_id
    FROM llm_global_setting WHERE user_id = owner_id FOR SHARE;
  SELECT embedding_profile(p) INTO active
    FROM llm_provider_config p WHERE p.user_id = owner_id AND p.id = provider_id;
  IF active IS NULL OR NEW.metadata::jsonb->'embedding_profile' IS DISTINCT FROM active THEN
    RAISE EXCEPTION 'Embedding profile changed during vectorization; retry the batch';
  END IF;
  IF TG_OP = 'UPDATE' AND NEW.content IS DISTINCT FROM OLD.content THEN
    DELETE FROM embedding_index_copy WHERE chunk_id = NEW.id;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER verify_vector_profile BEFORE INSERT OR UPDATE OF content, embedding ON vector_store
  FOR EACH ROW EXECUTE FUNCTION guard_embedding_write();
