-- One statement, one MVCC snapshot. Pending delivery is lag rather than corruption.
-- Reconstruct balances from postings and projected totals from *consumed* events.
CREATE VIEW ledger_audit AS
WITH totals AS (
    SELECT p.account_id, sum(p.delta_cents) AS net,
           sum(p.delta_cents) FILTER (WHERE i.event_id IS NOT NULL) AS applied_net,
           count(i.event_id) AS applied_count
    FROM posting p LEFT JOIN inbox i ON i.event_id = p.transfer_id
    GROUP BY p.account_id
), balances AS (
    SELECT sum(a.opening_cents) AS opening, sum(a.balance_cents) AS current_total,
           count(*) FILTER (WHERE a.balance_cents <> a.opening_cents + coalesce(t.net, 0))
               AS balance_errors,
           count(*) FILTER (WHERE f.account_id IS NULL OR f.net_cents <> coalesce(t.applied_net, 0)
                            OR f.events <> coalesce(t.applied_count, 0)) AS projection_errors
    FROM account a LEFT JOIN totals t ON t.account_id = a.id
         LEFT JOIN flow_projection f ON f.account_id = a.id
), bundles AS (
    SELECT r.id, r.status, count(p.transfer_id) AS legs,
           count(*) FILTER (WHERE (p.account_id = r.source_id AND p.delta_cents = -r.amount_cents)
                              OR (p.account_id = r.target_id AND p.delta_cents = r.amount_cents)) AS matched
    FROM transfer_request r LEFT JOIN posting p ON p.transfer_id = r.id
    GROUP BY r.id
), delivery AS (
    SELECT count(*) FILTER (WHERE b.status='POSTED') AS posted,
           count(*) FILTER (WHERE b.status='REJECTED') AS rejected,
           count(*) FILTER (WHERE NOT (
               (b.status = 'POSTED' AND b.legs = 2 AND b.matched = 2 AND o.event_id IS NOT NULL)
               OR (b.status = 'REJECTED' AND b.legs = 0 AND o.event_id IS NULL))) AS bundle_errors,
           count(*) FILTER (WHERE o.event_id IS NOT NULL AND o.delivered_at IS NULL) AS unacknowledged,
           count(*) FILTER (WHERE b.status = 'POSTED' AND i.event_id IS NULL) AS unapplied,
           count(*) FILTER (WHERE o.delivered_at IS NOT NULL AND i.event_id IS NULL) AS delivery_errors,
           count(i.event_id) AS consumed
    FROM bundles b LEFT JOIN outbox o ON o.event_id = b.id
                   LEFT JOIN inbox i ON i.event_id = b.id
)
SELECT * FROM balances CROSS JOIN delivery;
