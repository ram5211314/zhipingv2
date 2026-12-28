"""CPU-only checks for the internal search service. No model download or external calls."""
import math
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai"))
import service


class EmbeddingTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"ZHIPING_SERVICE_TOKEN": "fixture-token"}))
        self.client = self.enterContext(TestClient(service.app, headers={
            "X-Zhiping-Service": "recruitment", "X-Zhiping-Service-Token": "fixture-token",
        }))
        for fn in (service.public_job_vector, service.encoder):
            fn.cache_clear()
            self.addCleanup(fn.cache_clear)

    def test_private_and_bounded(self):
        for key in ("X-Zhiping-Service", "X-Zhiping-Service-Token"):
            denied = self.client.post("/embeddings", headers={key: "other"}, json={"texts": ["test"]})
            self.assertEqual(denied.status_code, 403)
        for query, texts in ((True, ["one", "two"]), (False, []), (False, [" "]),
                             (False, ["x"] * 17), (True, ["文" * 161]), (False, ["文" * 701])):
            result = self.client.post("/embeddings", json={"query": query, "texts": texts})
            self.assertEqual(result.status_code, 422)
        self.assertEqual(service.encoder.cache_info().misses, 0)

    def test_missing_or_invalid_snapshot_is_isolated(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(patch.dict(os.environ, {"ZHIPING_BGE_DIR": directory}))
        for broken in (False, True):
            if broken:
                (Path(directory) / "vocab.txt").write_bytes(b"incorrect")
            result = self.client.post("/embeddings", json={"texts": ["虚构岗位"]})
            self.assertEqual(result.status_code, 503)
            self.assertEqual(self.client.get("/health").status_code, 200)

    def test_local_model(self):
        if not os.getenv("ZHIPING_BGE_DIR") and not Path(service.__file__).with_name("model").is_dir():
            self.skipTest("Run with ZHIPING_BGE_DIR or a packaged model to test the pinned snapshot")
        def encode(texts, query=False):
            response = self.client.post("/embeddings", json={"texts": texts, "query": query})
            self.assertEqual(response.status_code, 200)
            vectors = response.json()["vectors"]
            self.assertEqual(len(vectors), len(texts))
            for vector in vectors:
                self.assertEqual(len(vector), 512)
                self.assertAlmostEqual(math.hypot(*vector), 1, places=5)
            return vectors
        target, = encode(["首屏加载提速"], True)
        self.assertEqual(service.public_job_vector.cache_info().currsize, 0)
        jobs = ["页面性能优化工程师。减少浏览器渲染阻塞，缩短等待时间。", "园艺技术员。修剪树木，养护草坪。"]
        page, garden = encode(jobs)
        score = lambda v: sum(x * y for x, y in zip(target, v))
        self.assertGreater(score(page), score(garden))
        self.assertEqual(encode(jobs), [page, garden])
        self.assertEqual(service.public_job_vector.cache_info().hits, 2)


if __name__ == "__main__":
    unittest.main()
