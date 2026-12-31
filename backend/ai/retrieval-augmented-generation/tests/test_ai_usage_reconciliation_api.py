import unittest

from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

from fastapi.testclient import TestClient

from app.main import app
from config.config import get_settings

from services.ai_usage_accounting import (
    UsageAccountingUnavailable,
    UsageReservationStateError,
)


class AiUsageReconciliationApiTests(unittest.TestCase):

    def setUp(self):
        self.previous_accounting = getattr(
            app.state, "ai_usage_accounting", None
        )
        self.previous_overrides = app.dependency_overrides.copy()

        self.accounting = Mock()
        self.accounting.reconcile_uncertain_reservation.return_value = "SETTLED"
        app.state.ai_usage_accounting = self.accounting

        app.dependency_overrides[get_settings] = (
            lambda: SimpleNamespace(
                storeapp_rag_shared_token="test-token"
            )
        )

        self.client = TestClient(app)
        self.reservation_id = uuid4()
        self.idempotency_key = uuid4()

        self.url = (
            "/api/v1/internal/ai-usage/reservations/"
            f"{self.reservation_id}/settle"
        )

        self.payload = {
            "idempotency_key": str(self.idempotency_key),
            "actual_input_tokens": 25,
            "actual_output_tokens": 5,
            "provider_request_id": "reconciliation-test-request",
        }

    def tearDown(self):
        self.client.close()

        app.dependency_overrides.clear()
        app.dependency_overrides.update(self.previous_overrides)

        if self.previous_accounting is None:
            if hasattr(app.state, "ai_usage_accounting"):
                delattr(app.state, "ai_usage_accounting")
        else:
            app.state.ai_usage_accounting = self.previous_accounting

    def headers(self):
        return {"Authorization": "Bearer test-token"}

    def test_internal_token_is_required(self):
        response = self.client.post(self.url, json=self.payload)

        self.assertEqual(response.status_code, 401)
        self.accounting.reconcile_uncertain_reservation.assert_not_called()

    def test_invalid_internal_token_is_rejected(self):
        response = self.client.post(
            self.url,
            json=self.payload,
            headers={"Authorization": "Bearer invalid-token"},
        )

        self.assertEqual(response.status_code, 401)
        self.accounting.reconcile_uncertain_reservation.assert_not_called()

    def test_authenticated_request_reconciles_reservation(self):
        response = self.client.post(
            self.url,
            json=self.payload,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 200)
        self.assertEqual(
            response.json(),
            {
                "reservation_id": str(self.reservation_id),
                "status": "SETTLED",
            },
        )

        self.accounting.reconcile_uncertain_reservation.assert_called_once_with(
            reservation_id=str(self.reservation_id),
            idempotency_key=str(self.idempotency_key),
            actual_input_tokens=25,
            actual_output_tokens=5,
            provider_request_id="reconciliation-test-request",
        )

    def test_identical_retry_response_is_returned(self):
        self.accounting.reconcile_uncertain_reservation.return_value = (
            "ALREADY_SETTLED"
        )

        response = self.client.post(
            self.url,
            json=self.payload,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["status"], "ALREADY_SETTLED")

    def test_invalid_token_count_is_rejected(self):
        payload = dict(self.payload)
        payload["actual_input_tokens"] = -1

        response = self.client.post(
            self.url,
            json=payload,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 422)
        self.accounting.reconcile_uncertain_reservation.assert_not_called()

    def test_zero_total_usage_is_rejected(self):
        self.accounting.reconcile_uncertain_reservation.side_effect = (
            ValueError("Actual total tokens must be positive.")
        )

        payload = dict(self.payload)
        payload["actual_input_tokens"] = 0
        payload["actual_output_tokens"] = 0

        response = self.client.post(
            self.url,
            json=payload,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 422)

    def test_conflicting_reservation_state_returns_409(self):
        self.accounting.reconcile_uncertain_reservation.side_effect = (
            UsageReservationStateError("Reservation is not uncertain.")
        )

        response = self.client.post(
            self.url,
            json=self.payload,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 409)

    def test_redis_unavailability_returns_503(self):
        self.accounting.reconcile_uncertain_reservation.side_effect = (
            UsageAccountingUnavailable("Redis unavailable.")
        )

        response = self.client.post(
            self.url,
            json=self.payload,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 503)


if __name__ == "__main__":
    unittest.main()
