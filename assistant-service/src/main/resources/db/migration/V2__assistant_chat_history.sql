ALTER TABLE chat_sessions
    ADD COLUMN IF NOT EXISTS title VARCHAR(160);

ALTER TABLE chat_sessions
    ALTER COLUMN expires_at DROP NOT NULL;

UPDATE chat_sessions
SET expires_at = NULL;

UPDATE chat_sessions s
SET title = LEFT(first_turn.content, 80)
FROM (
    SELECT DISTINCT ON (session_id) session_id, content
    FROM chat_turns
    WHERE role = 'USER'
    ORDER BY session_id, turn_index ASC
) first_turn
WHERE s.session_id = first_turn.session_id
  AND (s.title IS NULL OR s.title = '');

ALTER TABLE chat_turns
    ADD COLUMN IF NOT EXISTS fallback_reason VARCHAR(64);

ALTER TABLE chat_turns
    ADD COLUMN IF NOT EXISTS products_json TEXT NOT NULL DEFAULT '[]';

ALTER TABLE chat_turns
    ADD COLUMN IF NOT EXISTS citations_json TEXT NOT NULL DEFAULT '[]';
