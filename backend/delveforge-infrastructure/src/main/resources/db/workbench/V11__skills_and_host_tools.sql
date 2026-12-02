-- 接受时冻结公开回执；没有可靠来源的旧记录保留空值。
ALTER TABLE input ADD COLUMN accepted_message_id TEXT;
ALTER TABLE input ADD COLUMN selected_skill_ids TEXT NOT NULL DEFAULT '[]';
ALTER TABLE input ADD COLUMN selected_skills TEXT NOT NULL DEFAULT '[]';
ALTER TABLE input ADD COLUMN skill_material TEXT NOT NULL DEFAULT '';
ALTER TABLE run ADD COLUMN capabilities TEXT;
ALTER TABLE run ADD COLUMN skill_refs TEXT NOT NULL DEFAULT '[]';
ALTER TABLE record ADD COLUMN skill_material TEXT NOT NULL DEFAULT '';
ALTER TABLE invocation ADD COLUMN executor TEXT NOT NULL DEFAULT 'CONTAINER';
UPDATE invocation SET executor='HOST' WHERE name IN ('Lookup','Preview');
CREATE TRIGGER immutable_run_capabilities BEFORE UPDATE OF capabilities ON run
WHEN OLD.capabilities IS NOT NEW.capabilities
BEGIN
    SELECT RAISE(ABORT, 'immutable run capabilities');
END;
