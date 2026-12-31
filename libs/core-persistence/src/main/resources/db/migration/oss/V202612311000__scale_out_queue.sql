-- Several copies of Core and of the orchestrator share the queue without waiting for each other.

ALTER TABLE orchestrator_queue
    ADD COLUMN seq BIGINT,
    ADD COLUMN ordering_key TEXT,
    ADD COLUMN claim_id UUID,
    ADD COLUMN claimed_until TIMESTAMPTZ,
    ADD COLUMN checkpoint JSONB;

-- Entries already in the table keep the order of their creation.
UPDATE orchestrator_queue q
SET seq = numbered.seq
FROM (SELECT id, row_number() OVER (ORDER BY created_at, id) AS seq FROM orchestrator_queue) numbered
WHERE q.id = numbered.id;

ALTER TABLE orchestrator_queue ALTER COLUMN seq SET NOT NULL;
ALTER TABLE orchestrator_queue ALTER COLUMN seq ADD GENERATED ALWAYS AS IDENTITY;
SELECT setval(
    pg_get_serial_sequence('orchestrator_queue', 'seq'),
    (SELECT coalesce(max(seq), 0) + 1 FROM orchestrator_queue),
    false);

UPDATE orchestrator_queue
SET ordering_key = CASE
        WHEN queue_category = 'TASK_EVENT'
            THEN 'JOB:' || coalesce(payload ->> 'jobId', entity_id::text)
        WHEN queue_category = 'ENTITY_EVENT' OR entity_type::text IN ('VM', 'SUBNET', 'VPC')
            THEN entity_type::text || ':' || entity_id
        WHEN queue_type IN (
            'CONTENT_DATACENTER_REPLICATE_COMMAND', 'CONTENT_DATACENTER_CLEANUP_COMMAND')
            THEN 'COPY:' || entity_id
    END
WHERE status IN ('PENDING', 'PROCESSING')
  AND queue_category IN ('COMMAND', 'TASK_EVENT', 'ENTITY_EVENT');

-- All services are stopped during this upgrade, so nobody works on these.
UPDATE orchestrator_queue SET claimed_until = now() WHERE status = 'PROCESSING';

CREATE INDEX idx_queue_open_by_key ON orchestrator_queue (queue_category, ordering_key, seq)
    WHERE status IN ('PENDING', 'PROCESSING');
CREATE INDEX idx_queue_pending_by_seq ON orchestrator_queue (queue_category, entity_type, seq)
    WHERE status = 'PENDING';
CREATE INDEX idx_queue_claimed_until ON orchestrator_queue (claimed_until)
    WHERE status = 'PROCESSING';
DROP INDEX idx_queue_polling;
DROP INDEX idx_queue_entry_category_status;

COMMENT ON COLUMN orchestrator_queue.seq IS 'Order in which entries were queued, whatever the clocks of the servers say';
COMMENT ON COLUMN orchestrator_queue.ordering_key IS 'Entries of one category with the same key are handled one after the other';
COMMENT ON COLUMN orchestrator_queue.claim_id IS 'The claim under which a copy works on the entry; it may only be changed under that claim';
COMMENT ON COLUMN orchestrator_queue.checkpoint IS 'What the command has set in motion, for the attempt after a worker died';
