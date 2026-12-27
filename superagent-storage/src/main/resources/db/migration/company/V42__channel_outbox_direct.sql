-- Outbound channel messages go out directly now: no approval step, no proposed / rejected states.
-- Rows that were waiting for approval or turned down are dropped; neither was ever sent.
DELETE FROM channel_outbox WHERE status IN ('proposed', 'rejected');
ALTER TABLE channel_outbox DROP COLUMN IF EXISTS approved;
