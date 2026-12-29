ALTER TABLE workspace ADD COLUMN reasoning_effort jsonb;
ALTER TABLE ai_connection ADD COLUMN reasoning_effort jsonb;
ALTER TABLE project ADD COLUMN reasoning_effort jsonb;
ALTER TABLE llm_models ADD COLUMN reasoning_levels jsonb;
