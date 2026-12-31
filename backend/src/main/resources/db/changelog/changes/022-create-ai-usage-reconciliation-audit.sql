-- ============================================================
-- Immutable administrative AI usage reconciliation audit.
-- ============================================================

CREATE TABLE ai_usage_reconciliation_audit
(
    id UUID PRIMARY KEY,

    reservation_id UUID NOT NULL UNIQUE
        REFERENCES ai_usage_reservations(id)
            ON DELETE RESTRICT,

    administrator_id UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    actual_input_tokens BIGINT NOT NULL
        CHECK (actual_input_tokens >= 0),

    actual_output_tokens BIGINT NOT NULL
        CHECK (actual_output_tokens >= 0),

    provider_request_id VARCHAR(255),

    reason VARCHAR(1000) NOT NULL
        CHECK (length(btrim(reason)) BETWEEN 1 AND 1000),

    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT chk_ai_usage_reconciliation_token_total
        CHECK (
            actual_input_tokens::NUMERIC
                + actual_output_tokens::NUMERIC > 0
            AND actual_input_tokens::NUMERIC
                + actual_output_tokens::NUMERIC <= 9007199254
        )
);

-- The command and its outcome have separate lifecycles.
-- An absent result row means the remote settlement is pending.

CREATE TABLE ai_usage_reconciliation_result
(
    audit_id UUID PRIMARY KEY
        REFERENCES ai_usage_reconciliation_audit(id)
            ON DELETE RESTRICT,

    result_status VARCHAR(20) NOT NULL
        CHECK (
            result_status IN ('SETTLED', 'ALREADY_SETTLED')
        ),

    completed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_ai_usage_reconciliation_admin_created
    ON ai_usage_reconciliation_audit(
        administrator_id,
        created_at DESC
    );

-- Reject changes to original administrative commands.

CREATE FUNCTION prevent_ai_usage_reconciliation_audit_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION
        'AI usage reconciliation audit records are immutable.'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_ai_usage_reconciliation_audit_no_update_delete
    BEFORE UPDATE OR DELETE
    ON ai_usage_reconciliation_audit
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ai_usage_reconciliation_audit_mutation();

CREATE TRIGGER trg_ai_usage_reconciliation_audit_no_truncate
    BEFORE TRUNCATE
    ON ai_usage_reconciliation_audit
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ai_usage_reconciliation_audit_mutation();

-- Confirmed result records are immutable as well.

CREATE TRIGGER trg_ai_usage_reconciliation_result_no_update_delete
    BEFORE UPDATE OR DELETE
    ON ai_usage_reconciliation_result
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ai_usage_reconciliation_audit_mutation();

CREATE TRIGGER trg_ai_usage_reconciliation_result_no_truncate
    BEFORE TRUNCATE
    ON ai_usage_reconciliation_result
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ai_usage_reconciliation_audit_mutation();
