-- Install from ISO: the ISO and the encrypted answer file, if any.
ALTER TABLE vms ADD COLUMN IF NOT EXISTS install JSONB;

COMMENT ON COLUMN vms.install IS
    'Install from ISO: isoItemId and an optional answerFile whose content is AES-GCM encrypted.';

-- Create commands from earlier versions carried guest passwords in plain text. The worker now
-- reads the encrypted settings from the VM row, so the copy can go.
UPDATE orchestrator_queue
SET payload = payload - 'customizationJson'
WHERE payload ? 'customizationJson';
