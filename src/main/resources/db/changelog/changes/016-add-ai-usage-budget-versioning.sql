-- ============================================================
-- AI USAGE BUDGET CONFIGURATION VERSIONING
-- ============================================================

ALTER TABLE ai_usage_budgets
    ADD COLUMN config_version BIGINT NOT NULL DEFAULT 1
        CHECK (config_version > 0);


-- Increment the version only when actual budget configuration
-- changes. Ignore no-op updates and caller-supplied versions.
CREATE OR REPLACE FUNCTION update_ai_usage_budget_version()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN

    IF ROW(
        NEW.scope_type,
        NEW.owner_id,
        NEW.provider,
        NEW.usage_family,
        NEW.capacity_tokens,
        NEW.refill_tokens_per_second,
        NEW.enabled
    ) IS DISTINCT FROM ROW(
        OLD.scope_type,
        OLD.owner_id,
        OLD.provider,
        OLD.usage_family,
        OLD.capacity_tokens,
        OLD.refill_tokens_per_second,
        OLD.enabled
    ) THEN

        IF OLD.config_version = 9223372036854775807 THEN
            RAISE EXCEPTION
                'AI usage budget configuration version exhausted.';
        END IF;

        NEW.config_version := OLD.config_version + 1;

        NEW.updated_at := GREATEST(
            clock_timestamp(),
            OLD.updated_at + INTERVAL '1 microsecond'
        );

    ELSE

        NEW.config_version := OLD.config_version;
        NEW.updated_at := OLD.updated_at;

    END IF;

    RETURN NEW;
END;
$$;


CREATE TRIGGER trg_ai_usage_budget_version
    BEFORE UPDATE ON ai_usage_budgets
    FOR EACH ROW
    EXECUTE FUNCTION update_ai_usage_budget_version();


-- Budgets must be disabled, not deleted.
-- This prevents stale Redis buckets from becoming active again
-- because a coordinator missed a deletion event.
CREATE OR REPLACE FUNCTION prevent_ai_usage_budget_delete()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN

    RAISE EXCEPTION
        'AI usage budgets cannot be deleted. Disable the budget instead.';

END;
$$;


CREATE TRIGGER trg_ai_usage_budget_prevent_delete
    BEFORE DELETE ON ai_usage_budgets
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ai_usage_budget_delete();


-- ============================================================
-- END OF MIGRATION
-- ============================================================