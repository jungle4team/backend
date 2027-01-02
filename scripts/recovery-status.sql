-- Run only with a read-only operator role on the same database as the recovery workers.
-- Aggregate visibility only. No member IDs, broker references, or order terms.
WITH work AS (
    SELECT 'ORDER' AS kind, state, trading_day, created_at,
           (state='UNKNOWN' AND (broker_order_no IS NULL OR EXISTS (
                SELECT 1 FROM live_order_events e WHERE e.order_id=o.id AND e.event_type='MANUAL_REVIEW'
           ))) AS manual
      FROM live_orders o
     WHERE state IN ('SUBMITTING','OPEN','PARTIALLY_FILLED','UNKNOWN')
    UNION ALL
    SELECT 'RECEIPT_CANCEL',state,trading_day,created_at,state='UNKNOWN'
      FROM live_receipt_cancels WHERE state IN ('SUBMITTING','OPEN','UNKNOWN')
), totals AS (
    SELECT kind, state, count(*) AS items, count(*) FILTER (WHERE manual) AS manual_review,
           min(trading_day) AS oldest_day, min(created_at) AS oldest_created_at
      FROM work GROUP BY kind,state
), leases AS (
    SELECT count(*) FILTER (WHERE owner IS NOT NULL AND expires_at > statement_timestamp()) AS active,
           count(*) FILTER (WHERE owner IS NOT NULL AND expires_at <= statement_timestamp()) AS expired,
           max(last_scan) AS latest_scan_start, max(last_audit) AS latest_audit_start
      FROM live_reconciliation_leases
)
SELECT l.*, t.kind,t.state,coalesce(t.items,0) AS items,coalesce(t.manual_review,0) AS manual_review,
       t.oldest_day,t.oldest_created_at
  FROM leases l LEFT JOIN totals t ON true ORDER BY kind,state;
