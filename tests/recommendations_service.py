"""Exercise the internal recommendation endpoint with fictional records and a fake DeepSeek SDK."""

import json
import os
import sys
import unittest
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from datetime import datetime, timedelta, timezone
from pathlib import Path
from threading import Event
from types import ModuleType, SimpleNamespace
from unittest.mock import MagicMock, Mock, patch

from fastapi.testclient import TestClient

if "__file__" in globals() and Path(__file__).is_file():
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai"))
import recommendations
import service


OWNER = 9912237
VERSION = 881112
RESUME = (
    "仅供离线测试的虚构简历｜佟纸鸢｜paper@example.invalid\n"
    "佟纸鸢使用 Vue 开发报名页面，手机号 13981234567\n"
    "尚未使用 React\n"
    "使用 React 开发组件库\n"
    "使用 SQL 优化查询"
)
JOBS = [
    {"id": 871231, "title": "风淋岛前端", "skills": "Vue、React、TypeScript",
     "requirements": "熟悉 Vue 或 React，开发报名页面。联系人薛棉锚，hr@example.invalid"},
    {"id": 871232, "title": "湖蓝数据", "skills": "SQL", "requirements": "使用 SQL 优化查询"},
    {"id": 871233, "title": "纸桥运维", "skills": "Redis、Python", "requirements": "同时掌握 Redis 和 Python"},
    {"id": 871234, "title": "蜡板后端", "skills": "Java", "requirements": "掌握 Java"},
]
HEADERS = {"X-Zhiping-Service": "recruitment", "X-Zhiping-Service-Token": "recommendation-test-token"}
BEIJING = timezone(timedelta(hours=8))


def response_for(value, finish_reason="stop"):
    return SimpleNamespace(choices=[SimpleNamespace(
        finish_reason=finish_reason, message=SimpleNamespace(content=json.dumps(value, ensure_ascii=False)),
    )])


class RecommendationsTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"ZHIPING_SERVICE_TOKEN": HEADERS["X-Zhiping-Service-Token"],
                                                  "ZHIPING_RAG_DEEPSEEK": "1", "ZHIPING_DEEPSEEK": "1",
                                                  "DEEPSEEK_API_KEY": "fictional-key"}))
        self.clock = self.enterContext(patch.object(recommendations, "datetime"))
        self.clock.now.return_value = datetime(2026, 12, 23, 13, 0, tzinfo=BEIJING)
        self.enterContext(patch.object(recommendations, "_recent", recommendations.OrderedDict()))
        sdk = ModuleType("openai")
        sdk.OpenAI = Mock()
        self.sdk = sdk.OpenAI
        sdk_client = MagicMock()
        self.complete = sdk_client.__enter__.return_value.chat.completions.create
        self.complete.side_effect = self.good_generation
        self.sdk.return_value = sdk_client
        self.enterContext(patch.dict(sys.modules, {"openai": sdk}))
        self.client = self.enterContext(TestClient(service.app, headers=HEADERS))

    def request(self, **overrides):
        return self.client.post("/recommend/review", json=self.payload(**overrides))

    def payload(self, **overrides):
        return {"owner_id": OWNER, "version": VERSION, "resume": RESUME, "jobs": JOBS,
                "generate": False, **overrides}

    def result(self, **overrides):
        response = self.request(**overrides)
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.headers["cache-control"], "no-store")
        self.assertNotIn("佟纸鸢", response.text)
        result = response.json()
        self.assertEqual(set(result), {"items", "enabled"})
        for item in result["items"]:
            self.assertEqual(set(item), {"id", "owner_id", "version", "rows", "groups", "guide", "remote"})
            self.assertEqual(item["owner_id"], overrides.get("owner_id", OWNER))
            self.assertEqual(item["version"], overrides.get("version", VERSION))
            self.assertLessEqual(len(item["guide"]), 3)
            self.assertEqual(len({hint["row"] for hint in item["guide"]}), len(item["guide"]))
            for row in item["rows"]:
                self.assertEqual(set(row), {"label", "state", "citations"})
            for hint in item["guide"]:
                self.assertEqual(set(hint), {"row", "line", "focus"})
                citations = item["rows"][hint["row"] - 1]["citations"]
                self.assertIn(hint["line"], citations or [0])
        return result

    def generation(self, options):
        supplied = json.loads(options["messages"][1]["content"])
        items = []
        for job in supplied["items"]:
            row = next((row for row in job["rows"] if row["state"] == "待核实"), job["rows"][0])
            line = row["evidence"][-1]["line"] if row["evidence"] else 0
            items.append({"job": job["job"], "guide": [{"row": row["row"], "state": row["state"],
                                                        "line": line, "focus": "result"}]})
        return {"batch": supplied["batch"], "items": items}

    def good_generation(self, **options):
        return response_for(self.generation(options))

    def test_local_evidence_order_groups_and_guide(self):
        result = self.result()
        self.assertTrue(result["enabled"])
        self.assertEqual([item["id"] for item in result["items"]], [job["id"] for job in JOBS])
        self.assertTrue(all(not item["remote"] for item in result["items"]))
        first = result["items"][0]
        self.assertEqual(first["rows"], [
            {"label": "Vue", "state": "有原文依据", "citations": [2]},
            {"label": "React", "state": "待核实", "citations": [3, 4]},
            {"label": "TypeScript", "state": "未提及", "citations": []},
        ])
        self.assertEqual(first["groups"], [{"operator": "ANY", "labels": ["Vue", "React"]}])
        self.assertEqual(first["guide"], [{"row": 1, "line": 2, "focus": "action"},
                                          {"row": 2, "line": 3, "focus": "context"},
                                          {"row": 3, "line": 0, "focus": "context"}])
        self.assertEqual(result["items"][2]["groups"], [{"operator": "ALL", "labels": ["Redis", "Python"]}])
        self.assertEqual(self.result(jobs=[], generate=True)["items"], [])
        self.sdk.assert_not_called()

    def test_strict_request_and_service_boundary(self):
        for headers in ({"X-Zhiping-Service": "public"}, {"X-Zhiping-Service-Token": "wrong"}):
            with self.subTest(headers=headers):
                response = self.client.post("/recommend/review", json=self.payload(generate=True), headers=headers)
                self.assertEqual(response.status_code, 403)
                self.assertEqual(response.headers["cache-control"], "no-store")
        invalid = [
            self.payload(owner_id=True), self.payload(owner_id=-1), self.payload(owner_id=str(OWNER)),
            self.payload(version=-1), self.payload(version=float(VERSION)), self.payload(generate="true"),
            self.payload(resume="x" * 12001), self.payload(extra="纸鸢"),
            self.payload(jobs=[JOBS[0], JOBS[0]]),
            self.payload(jobs=[{**JOBS[0], "id": index} for index in range(1, 10)]),
            self.payload(jobs=[{**JOBS[0], "id": True}]), self.payload(jobs=[{**JOBS[0], "organization": "纸鸢"}]),
            self.payload(jobs=[{**JOBS[0], "title": "  "}]),
            self.payload(jobs=[{**JOBS[0], "skills": "x" * 241}]),
            self.payload(jobs=[{**JOBS[0], "requirements": "x" * 4001}]),
            {key: value for key, value in self.payload().items() if key != "generate"},
        ]
        for index, payload in enumerate(invalid):
            with self.subTest(index=index):
                response = self.client.post("/recommend/review", json=payload)
                self.assertEqual(response.status_code, 422)
                self.assertEqual(response.headers["cache-control"], "no-store")
                self.assertNotIn("纸鸢", response.text)
        self.sdk.assert_not_called()

    def test_remote_gate_and_unsuitable_rows(self):
        for key, value in [("ZHIPING_RAG_DEEPSEEK", "0"), ("ZHIPING_DEEPSEEK", "0"), ("DEEPSEEK_API_KEY", " ")]:
            with self.subTest(key=key), patch.dict(os.environ, {key: value}):
                result = self.result(generate=True)
                self.assertFalse(result["enabled"])
                self.assertFalse(any(item["remote"] for item in result["items"]))
        for hour in [9, 11, 14, 17]:
            self.clock.now.return_value = datetime(2026, 12, 23, hour, 0, tzinfo=BEIJING)
            self.assertFalse(self.result(generate=True)["enabled"])
        self.clock.now.return_value = datetime(2026, 12, 26, 10, 0, tzinfo=BEIJING)
        jobs = [{**JOBS[0], "skills": "虚构内部系统"}, {**JOBS[1], "skills": ""}]
        result = self.result(jobs=jobs, generate=True)
        self.assertTrue(result["enabled"])
        self.assertEqual(result["items"][1]["guide"], [])
        self.sdk.assert_not_called()

    def test_success_is_gated_bounded_and_reuses_verified_numbers(self):
        local = self.result()
        result = self.result(generate=True)
        self.assertEqual([item["remote"] for item in result["items"]], [True, True, True, False])
        self.assertEqual(result["items"][0]["guide"], [{"row": 2, "line": 4, "focus": "result"}])
        self.assertEqual(result["items"][2]["guide"], [{"row": 1, "line": 0, "focus": "result"}])
        for verified, generated in zip(local["items"], result["items"], strict=True):
            self.assertEqual(verified["rows"], generated["rows"])
            self.assertEqual(verified["groups"], generated["groups"])
        self.sdk.assert_called_once_with(api_key="fictional-key", base_url="https://api.deepseek.com",
                                         timeout=4, max_retries=0)
        self.complete.assert_called_once()
        options = self.complete.call_args.kwargs
        self.assertEqual(options["model"], "deepseek-flash")
        self.assertEqual(options["extra_body"], {"thinking": {"type": "disabled"}})
        self.assertEqual(options["response_format"], {"type": "json_object"})
        content = options["messages"][1]["content"]
        material = json.loads(content)
        self.assertEqual(set(material), {"batch", "items"})
        self.assertEqual(len(material["items"]), 3)
        self.assertLess(len(content), 5000)
        self.assertIn("报名页面", material["items"][0]["rows"][0]["evidence"][0]["excerpt"])
        self.assertIn("熟悉", material["items"][0]["rows"][0]["requirement"])
        for private in ("佟纸鸢", "薛棉锚", "example.invalid", "13981234567", str(OWNER), str(VERSION),
                        "owner_id", "version", str(JOBS[0]["id"]), JOBS[0]["title"], JOBS[3]["title"]):
            self.assertNotIn(private, content)
        self.assertEqual(self.result(generate=True), result)
        self.complete.assert_called_once()
        self.assertNotIn("佟纸鸢", str(recommendations._recent))
        self.result(generate=True, version=VERSION + 1)
        self.assertEqual(self.complete.call_count, 2)

    def test_fabricated_or_out_of_scope_generation_falls_back_as_a_batch(self):
        def edit(response, **changes):
            response["items"][0]["guide"][0].update(changes)

        invalid = {
            "invented evidence": lambda result: edit(result, line=900),
            "cross-job evidence": lambda result: edit(result, line=5),
            "unverified evidence": lambda result: edit(result, line=0),
            "changed conclusion": lambda result: edit(result, state="有原文依据"),
            "unexpected free text": lambda result: edit(result, explanation="纸鸢"),
            "unexpected focus": lambda result: edit(result, focus="offer"),
            "noninteger index": lambda result: edit(result, row="2"),
            "invented row": lambda result: edit(result, row=99),
            "unknown job": lambda result: result["items"][2].update(job=8),
            "cross-job guides": lambda result: result["items"].reverse(),
            "foreign identity": lambda result: result["items"][0].update(owner_id=OWNER + 1),
            "old version": lambda result: result.update(version=VERSION - 1),
            "old batch": lambda result: result.update(batch="0" * 32),
            "duplicate row": lambda result: result["items"][0]["guide"].extend(result["items"][0]["guide"]),
            "partial batch": lambda result: result["items"].pop(),
        }
        for index, (label, alter) in enumerate(invalid.items()):
            def bad_generation(**options):
                result = self.generation(options)
                alter(result)
                return response_for(result)

            with self.subTest(label=label):
                self.complete.side_effect = bad_generation
                version = VERSION + index
                self.assertEqual(self.result(generate=True, version=version), self.result(version=version))

    def test_timeout_malformed_blank_and_truncated_generation(self):
        failures = [TimeoutError("pretend SDK timeout"), response_for({"batch": "0"}, finish_reason="length")]
        for text in [None, "  ", "{bad json"]:
            failures.append(SimpleNamespace(choices=[SimpleNamespace(finish_reason="stop",
                                                                     message=SimpleNamespace(content=text))]))
        self.complete.side_effect = failures
        for index in range(len(failures)):
            version = VERSION + index
            self.assertEqual(self.result(generate=True, version=version), self.result(version=version))
            self.assertEqual(self.result(generate=True, version=version), self.result(version=version))
            self.assertEqual(self.complete.call_count, index + 1)

    def test_duplicate_json_fields_and_old_response_replay_are_rejected(self):
        replies = []

        def generate(**options):
            response = self.good_generation(**options)
            replies.append(response)
            if len(replies) == 2:
                return replies[0]
            if len(replies) == 3:
                message = response.choices[0].message
                message.content = message.content.replace('"row": 2', '"row": 999, "row": 2', 1)
            return response

        self.complete.side_effect = generate
        self.assertTrue(self.result(generate=True)["items"][0]["remote"])
        for version in (VERSION + 1, VERSION + 2):
            self.assertEqual(self.result(generate=True, version=version), self.result(version=version))

    def test_cooldown_expires_and_concurrent_request_remains_local(self):
        entered, release = Event(), Event()

        def slow_generation(**options):
            entered.set()
            if not release.wait(5):
                raise TimeoutError("test barrier timed out")
            return self.good_generation(**options)

        self.complete.side_effect = slow_generation
        with patch.object(recommendations, "monotonic", return_value=100.0) as clock, ThreadPoolExecutor() as pool:
            pending = pool.submit(self.result, generate=True)
            try:
                self.assertTrue(entered.wait(5))
                self.assertEqual(self.result(generate=True), self.result())
                self.assertEqual(self.result(generate=True, owner_id=OWNER + 1), self.result(owner_id=OWNER + 1))
                self.complete.assert_called_once()
            finally:
                release.set()
            first = pending.result(timeout=5)
            self.assertEqual(first, self.result(generate=True))
            clock.return_value += recommendations.RECENT_SECONDS
            self.assertEqual(first, self.result(generate=True))
            self.assertEqual(self.complete.call_count, 2)

    def test_omitted_suggestions_use_local_guide(self):
        def generate(**options):
            response = deepcopy(self.generation(options))
            response["items"][0]["guide"] = []
            return response_for(response)

        self.complete.side_effect = generate
        local = self.result()
        result = self.result(generate=True)
        self.assertEqual(result["items"][0], local["items"][0])
        self.assertTrue(result["items"][1]["remote"])


if __name__ == "__main__":
    unittest.main()
