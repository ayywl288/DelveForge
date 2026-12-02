-- 旧记录不能由时间或文本反推来源。已有 pending 输入将在首次消费时建立关联。
ALTER TABLE input ADD COLUMN record_seq INTEGER REFERENCES record(seq);
CREATE UNIQUE INDEX input_user_record ON input(record_seq) WHERE record_seq IS NOT NULL;
CREATE INDEX input_pending_conversation ON input(conversation_id, seq) WHERE consumed=0;
CREATE INDEX invocation_active_run ON invocation(run_id) WHERE state='ADMITTED';
CREATE INDEX run_conversation ON run(conversation_id);
