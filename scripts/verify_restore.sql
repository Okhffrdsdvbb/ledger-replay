-- Compare two quiet copies using psql -XqAt -v ON_ERROR_STOP=1.
-- Run the application audit in the same snapshot as the deterministic export.
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL TIME ZONE 'UTC';
SET LOCAL datestyle = 'ISO, YMD';
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM ledger_audit
        WHERE opening = current_total
          AND balance_errors = 0 AND projection_errors = 0
          AND bundle_errors = 0 AND delivery_errors = 0
    ) THEN
        RAISE EXCEPTION 'Ledger reconciliation failed';
    END IF;
END
$$;
SELECT 'audit', to_jsonb(t) FROM ledger_audit t;
SELECT 'account', to_jsonb(t) FROM account t ORDER BY id;
SELECT 'transfer', to_jsonb(t) FROM transfer_request t ORDER BY id;
SELECT 'posting', to_jsonb(t) FROM posting t ORDER BY transfer_id, account_id;
SELECT 'outbox', to_jsonb(t) FROM outbox t ORDER BY event_id;
SELECT 'inbox', to_jsonb(t) FROM inbox t ORDER BY event_id;
SELECT 'projection', to_jsonb(t) FROM flow_projection t ORDER BY account_id;
COMMIT;
