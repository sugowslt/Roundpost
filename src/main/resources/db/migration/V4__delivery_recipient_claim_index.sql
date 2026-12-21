CREATE INDEX idx_webhook_deliveries_recipient_claim
    ON webhook_deliveries(subscription_id, next_attempt_at, id)
    WHERE status IN ('PENDING', 'RETRY_WAIT', 'PROCESSING');
