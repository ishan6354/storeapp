-- ============================================================
-- AI USAGE REDIS INITIALIZATION STATE
-- ============================================================

ALTER TABLE ai_usage_budgets
    ADD COLUMN redis_initialized_at TIMESTAMPTZ;


-- NULL means the budget has never been initialized in Redis.
-- A non-NULL value means a missing Redis bucket must fail closed.

-- ============================================================
-- END OF MIGRATION
-- ============================================================