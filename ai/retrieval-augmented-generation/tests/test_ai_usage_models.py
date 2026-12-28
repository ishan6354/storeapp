import unittest

from uuid import uuid4

from services.ai_usage_models import UsageOperationContext


class UsageOperationContextTests(unittest.TestCase):

    def create_context(self, **overrides):
        values = {
            "owner_id": str(uuid4()),
            "operation_id": str(uuid4()),
            "operation_type": "DOCUMENT_INDEXING",
            "ai_job_id": str(uuid4()),
            "index_version_id": str(uuid4()),
            "job_attempt_number": 1,
        }

        values.update(overrides)

        return UsageOperationContext(**values)

    def test_accepts_valid_indexing_context(self):

        context = self.create_context()

        self.assertEqual(
            context.operation_type,
            "DOCUMENT_INDEXING",
        )

        self.assertEqual(context.job_attempt_number, 1)

    def test_normalizes_uuid_values(self):

        owner_id = uuid4()

        context = self.create_context(
            owner_id=str(owner_id).upper(),
        )

        self.assertEqual(context.owner_id, str(owner_id))

    def test_accepts_image_indexing_context(self):

        context = self.create_context(
            operation_type="IMAGE_INDEXING",
        )

        self.assertEqual(
            context.operation_type,
            "IMAGE_INDEXING",
        )

    def test_accepts_search_without_ai_job(self):

        context = self.create_context(
            operation_type="IMAGE_SEARCH",
            ai_job_id=None,
            index_version_id=None,
            job_attempt_number=None,
        )

        self.assertIsNone(context.ai_job_id)
        self.assertIsNone(context.job_attempt_number)

    def test_rejects_invalid_owner_uuid(self):

        with self.assertRaises(ValueError):
            self.create_context(owner_id="invalid")

    def test_rejects_invalid_operation_uuid(self):

        with self.assertRaises(ValueError):
            self.create_context(operation_id="invalid")

    def test_rejects_unknown_operation_type(self):

        with self.assertRaises(ValueError):
            self.create_context(
                operation_type="UNKNOWN_OPERATION",
            )

    def test_rejects_attempt_without_job_id(self):

        with self.assertRaises(ValueError):
            self.create_context(
                ai_job_id=None,
                job_attempt_number=1,
            )

    def test_rejects_missing_attempt_for_job(self):

        with self.assertRaises(ValueError):
            self.create_context(
                job_attempt_number=None,
            )

    def test_rejects_zero_attempt_number(self):

        with self.assertRaises(ValueError):
            self.create_context(
                job_attempt_number=0,
            )

    def test_rejects_boolean_attempt_number(self):

        with self.assertRaises(ValueError):
            self.create_context(
                job_attempt_number=True,
            )


if __name__ == "__main__":
    unittest.main()