"""Run with python tests/drafts_service.py. The tests never open a database connection."""
from contextlib import contextmanager
from copy import deepcopy
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from fastapi import HTTPException
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai"))
import service


class MemoryCollection:
    def __init__(self):
        self.documents = {}

    @staticmethod
    def matches(document, query):
        for field, condition in query.items():
            if field == "$or":
                if not any(MemoryCollection.matches(document, alternative) for alternative in condition):
                    return False
            elif not isinstance(condition, dict):
                if document.get(field) != condition:
                    return False
            elif "$exists" in condition:
                if (field in document) != condition["$exists"]:
                    return False
            elif "$gt" in condition:
                if field not in document or document[field] <= condition["$gt"]:
                    return False
            elif "$lt" in condition:
                if field not in document or document[field] >= condition["$lt"]:
                    return False
        return True

    def find_one(self, query):
        document = self.documents.get(query["_id"])
        if document is not None and self.matches(document, query):
            return deepcopy(document)

    def replace_one(self, query, document):
        matched = self.find_one(query) is not None
        if matched:
            self.documents[query["_id"]] = deepcopy(document)
        return SimpleNamespace(matched_count=int(matched))

    def update_one(self, query, updates, *, upsert=False):
        owner = query["_id"]
        if upsert:
            self.documents.setdefault(owner, {"_id": owner, **updates["$setOnInsert"]})
        matched = self.find_one(query) is not None
        if matched and "$unset" in updates:
            for field in updates["$unset"]:
                self.documents[owner].pop(field, None)
        return SimpleNamespace(modified_count=int(matched))


class DraftTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(service.app, headers={"X-Zhiping-Service": "recruitment"})
        self.collection = MemoryCollection()
        self.original_storage = service.draft_storage
        self.enterContext(patch.dict(os.environ, {"ZHIPING_DEEPSEEK": "0", "ZHIPING_MONGO_URI": "",
                                                "ZHIPING_SERVICE_TOKEN": ""}))

        @contextmanager
        def test_storage():
            yield self.collection

        self.enterContext(patch.object(service, "draft_storage", test_storage))

    def parse(self, **values):
        response = self.client.post("/analyze", json={"mode": "parse", "owner_id": 11, "version": 2, **values})
        self.assertEqual(response.status_code, 200)
        return response.json()

    def test_private_attachment_draft_reloads_and_discards(self):
        data = self.parse(file={"name": "demo.txt", "data": "UHl0aG9u"})
        stored = self.collection.documents[11]
        self.assertEqual(stored["result"]["draft"], "Python")
        self.assertNotIn("UHl0aG9u", repr(stored))
        self.assertNotIn("demo.txt", repr(stored))
        self.assertEqual(data["base_version"], 2)
        self.assertEqual(self.client.get("/drafts/11").json(), {"enabled": True, "draft": data})
        path = "/" + data["draft_id"]
        self.assertIsNone(self.client.get("/drafts/12", params={"draft_id": data["draft_id"]}).json()["draft"])
        self.assertFalse(self.client.delete("/drafts/12" + path).json()["deleted"])
        self.assertTrue(self.client.delete("/drafts/11" + path).json()["deleted"])
        self.assertIsNone(self.client.get("/drafts/11").json()["draft"])
        self.assertNotIn("result", self.collection.documents[11])

    def test_expired_and_replaced_drafts_are_unavailable(self):
        old = self.parse(resume="Python")
        current = self.parse(resume="Java")
        self.assertFalse(self.client.delete("/drafts/11/" + old["draft_id"]).json()["deleted"])
        self.assertEqual(self.client.get("/drafts/11").json()["draft"], current)
        self.collection.documents[11]["expires_at"] = datetime.now(timezone.utc) - timedelta(seconds=1)
        self.assertIsNone(self.client.get("/drafts/11").json()["draft"])
        self.assertFalse(self.client.delete("/drafts/11/" + current["draft_id"]).json()["deleted"])

    def test_slow_parse_cannot_replace_or_recreate_a_newer_draft(self):
        with patch.object(service, "time_ns", return_value=100):
            current = self.parse(resume="Java", version=3)
        with patch.object(service, "time_ns", return_value=50):
            self.assertTrue(self.parse(resume="Old text", version=3)["draft_superseded"])
        self.assertTrue(self.parse(resume="Old version", version=2)["draft_superseded"])
        self.assertEqual(self.client.get("/drafts/11").json()["draft"], current)
        self.assertTrue(self.client.delete("/drafts/11/" + current["draft_id"]).json()["deleted"])
        with patch.object(service, "time_ns", return_value=60):
            self.assertTrue(self.parse(resume="Old text", version=3)["draft_superseded"])
        self.assertIsNone(self.client.get("/drafts/11").json()["draft"])
        self.assertIn("draft_id", self.parse(resume="New text", version=3))

    def test_offline_parse_works_when_storage_is_disabled_or_unavailable(self):
        with patch.object(service, "draft_storage", self.original_storage):
            self.assertEqual(self.client.get("/drafts/11").json(), {"enabled": False, "draft": None})
            data = self.parse(resume="Python")
            self.assertNotIn("draft_id", data)
            self.assertEqual(data["draft"], "Python")
        with patch.object(service, "draft_storage", side_effect=HTTPException(503)):
            self.assertEqual(self.client.get("/drafts/11").status_code, 503)
            self.assertTrue(self.parse(resume="Python")["draft_storage_unavailable"])

    def test_queued_parse_skips_external_coaching_and_cannot_replace_a_draft(self):
        existing = self.parse(resume="Java")
        with patch.object(service, "optional_coaching", side_effect=AssertionError("Unexpected coaching")):
            data = self.parse(owner_id=None, local_only=True, file={"name": "demo.txt", "data": "UHl0aG9u"})
        self.assertEqual(data["draft"], "Python")
        self.assertNotIn("draft_id", data)
        self.assertEqual(self.client.get("/drafts/11").json()["draft"], existing)

    def test_internal_header_is_required(self):
        response = self.client.get("/drafts/11", headers={"X-Zhiping-Service": "wrong"})
        self.assertEqual(response.status_code, 403)
        with patch.dict(os.environ, {"ZHIPING_SERVICE_TOKEN": "example-token"}):
            self.assertEqual(self.client.get("/drafts/11").status_code, 403)
            self.assertEqual(self.client.get("/drafts/11", headers={"X-Zhiping-Service-Token": "wrong"}).status_code, 403)
            self.assertEqual(self.client.get("/drafts/11", headers={"X-Zhiping-Service-Token": "example-token"}).status_code, 200)


if __name__ == "__main__":
    unittest.main()
