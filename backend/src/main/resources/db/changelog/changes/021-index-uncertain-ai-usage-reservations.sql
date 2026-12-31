-- ============================================================
-- Index uncertain AI reservations for administrative reporting.
-- ============================================================

CREATE INDEX idx_ai_usage_reservations_uncertain
    ON ai_usage_reservations(uncertain_at, id)
    WHERE status = 'UNCERTAIN';
