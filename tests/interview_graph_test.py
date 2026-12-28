"""Run with python tests/interview_graph_test.py. The interview graph runs offline."""

import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai"))
import interview_graph
import service


JOB = {"title": "前端工程师", "skills": "React、Vue、TypeScript", "requirements": "维护组件库；优化交付质量"}
PRIVATE_MARKER = "仅候选人可见的虚构简历段落"
RESUME = f"{PRIVATE_MARKER}\n在公益项目中使用 Vue 制作报名页面"
DETAILS = [
    "在报名系统项目中，表单会被重复提交。我负责提交流程，在按钮点击后加了提交锁，并在接口失败时释放锁。",
    "我比较了提交锁和服务端幂等方案。我选择了服务端幂等，因为网络重试会绕过前端限制。",
    "我记录了上线前后的重复提交率，使用同一组请求各测量了两轮。结果是重复提交率从8%降到1%。",
]


class InterviewTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"ZHIPING_SERVICE_TOKEN": "interview-test-token"}))
        self.enterContext(patch.object(service, "optional_coaching", side_effect=AssertionError("Unexpected coaching")))
        self.client = TestClient(service.app, headers={"X-Zhiping-Service": "recruitment",
                                                       "X-Zhiping-Service-Token": "interview-test-token"})

    def step(self, previous=None, answer="", *, job=JOB, resume=RESUME):
        response = self.client.post("/interview/step", json={"job": job, "resume": resume,
                                                            "state": previous, "answer": answer})
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.headers["cache-control"], "no-store")
        self.assertNotIn(PRIVATE_MARKER, response.text)
        result = response.json()
        self.assertEqual(set(result), {"title", "plan", "index", "followup", "next", "complete", "history", "report"})
        self.assertEqual(len(result["plan"]), 3)
        if previous is not None:
            self.assertEqual(result["history"][:-1], previous["history"])
            self.assertEqual(result["plan"], previous["plan"])
            self.assertEqual(result["history"][-1], {"index": previous["index"], "followup": previous["followup"],
                                                     "prompt": previous["next"], "answer": answer,
                                                     "feedback": result["history"][-1]["feedback"]})
            self.assertTrue(result["history"][-1]["feedback"])
        return result

    def test_sufficient_answers_skip_followups_and_finish(self):
        state = self.step()
        self.assertIn("Vue", state["plan"][0])
        self.assertIn("前端工程师", state["next"])
        self.assertIn("React", state["plan"][1])
        self.assertIn("优化交付质量", state["plan"][2])
        self.assertEqual(state, self.step())
        for index, answer in enumerate(DETAILS, start=1):
            self.assertEqual(state["index"], index)
            updated = self.step(state, answer)
            self.assertEqual(updated, self.step(state, answer))
            self.assertFalse(updated["followup"])
            state = updated
        self.assertTrue(state["complete"])
        self.assertEqual(state["index"], 3)
        self.assertEqual(state["next"], "")
        self.assertEqual(len(state["history"]), 3)
        self.assertEqual(set(state["report"]), {"summary", "strengths", "suggestions"})
        self.assertEqual(len(state["report"]["strengths"]), 3)
        self.assertEqual(state["report"]["suggestions"], [])

    def test_each_topic_has_at_most_one_targeted_followup(self):
        state = self.step()
        pasted = ("项目中 Vue Java React 123，我负责 Vue React Java 456",
                  "方案 对比 选择 原因 123456", "测量 结果 提升 降低 123456")
        keywords = ("任务", "做法", "数据")
        for index, (answer, keyword) in enumerate(zip(pasted, keywords), start=1):
            pending = self.step(state, answer)
            self.assertTrue(pending["followup"])
            self.assertEqual(pending["index"], index)
            self.assertIn(keyword, pending["next"])
            with TestClient(service.app, headers=self.client.headers) as fresh_client:
                resumed = fresh_client.post("/interview/step", json={"job": JOB, "resume": RESUME,
                                                                     "state": pending, "answer": "还不清楚"})
            self.assertEqual(resumed.status_code, 200)
            state = resumed.json()
            self.assertFalse(state["followup"])
            self.assertEqual(state["index"], min(index + 1, 3))
        self.assertTrue(state["complete"])
        self.assertEqual([item["followup"] for item in state["history"]], [False, True] * 3)
        self.assertEqual(state["report"]["strengths"], [])
        self.assertEqual(len(state["report"]["suggestions"]), 3)

    def test_followup_uses_the_topic_gap_and_combines_answers(self):
        first = self.step()
        followup = self.step(first, "在报名系统项目中，表单会被重复提交。")
        self.assertIn("你自己实际做了哪一步", followup["next"])
        self.assertIn("亲自做了哪一步", followup["history"][-1]["feedback"])
        second = self.step(followup, "我负责提交流程，给报名表单加了提交锁。")
        self.assertEqual(second["index"], 2)
        self.assertIn("自己负责的动作", second["history"][-1]["feedback"])
        third = self.step(second, DETAILS[1])
        complete = self.step(third, DETAILS[2])
        self.assertEqual(len(complete["report"]["strengths"]), 3)

    def test_attachment_only_and_maximum_job_length(self):
        job = {"title": "工程师" * 26 + "岗位", "skills": "技能" * 120, "requirements": "测试" * 2000}
        state = self.step(job=job, resume="")
        self.assertIn("假设案例", state["next"])
        self.assertEqual(len(state["title"]), 80)
        self.assertTrue(all(len(label) <= 40 for label in state["plan"]))
        self.assertLessEqual(len(state["next"]), 220)

    def test_request_validation_and_service_token(self):
        body = {"job": JOB, "resume": RESUME, "state": None, "answer": ""}
        for headers in ({"X-Zhiping-Service": "recruitment"},
                        {"X-Zhiping-Service": "recruitment", "X-Zhiping-Service-Token": "wrong"}):
            self.assertEqual(TestClient(service.app).post("/interview/step", json=body, headers=headers).status_code,
                             403)
        for changes in ({"answer": "预先回答"}, {"job": {"title": "短"}}, {"resume": PRIVATE_MARKER * 1500},
                        {"state": self.step(), "answer": " "}, {"state": self.step(), "answer": "长" * 1501}):
            response = self.client.post("/interview/step", json=body | changes)
            self.assertEqual(response.status_code, 422)
            self.assertNotIn(PRIVATE_MARKER, response.text)
        self.assertEqual(self.client.post("/analyze", json={"mode": "interview"}).status_code, 422)

    def test_tracing_is_disabled_even_with_external_tracing_enabled(self):
        from langsmith.utils import tracing_is_enabled

        compiled = interview_graph.compiled_graph()

        def graph_without_trace():
            self.assertFalse(tracing_is_enabled())
            return compiled

        with patch.dict(os.environ, {"LANGSMITH_TRACING": "true", "LANGCHAIN_TRACING_V2": "true"}), \
                patch.object(interview_graph, "compiled_graph", side_effect=graph_without_trace):
            self.assertIn("Vue", self.step()["next"])


if __name__ == "__main__":
    unittest.main()
