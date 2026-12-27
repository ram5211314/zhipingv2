"""Run with python tests/matching_service.py. Only fictional inputs are used."""
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai"))
import service


class MatchingTests(unittest.TestCase):
    def setUp(self):
        self.client = self.enterContext(TestClient(service.app, headers={"X-Zhiping-Service": "recruitment"}))
        self.enterContext(patch.dict(os.environ, {"ZHIPING_SERVICE_TOKEN": ""}))
        self.coaching = self.enterContext(patch.object(service, "optional_coaching"))

    def match(self, resume, skills, requirements="", *, version=1, owner_id=420):
        response = self.client.post("/analyze", json={
            "mode": "match", "owner_id": owner_id, "version": version, "resume": resume,
            "job": {"title": "虚构开发职位", "requirements": requirements, "skills": skills},
        })
        self.assertEqual(response.status_code, 200)
        data = response.json()
        self.assertEqual(data["owner_id"], owner_id)
        self.assertEqual(data["version"], version)
        self.assertEqual(data["title"], "虚构开发职位")
        self.assertEqual(data["requirements"], requirements)
        self.assertIn(f"简历版本 {version}", data["text"])
        self.assertEqual(data["source"], "本地规则分析")
        self.coaching.assert_not_called()
        return data

    def test_versions_keep_original_line_numbers(self):
        first = self.match("虚构项目\n\n使用 Python 编写报表\r\n没有接触 Vue", "Python, Vue, Docker", version=3)
        second = self.match("虚构项目\n使用 Vue 重写表单\n计划学习 Python", "Python, Vue, Docker", version=4)
        for result, expected in ((first, [("有原文依据", [3]), ("待核实", [4]), ("未提及", [])]),
                                 (second, [("待核实", [3]), ("有原文依据", [2]), ("未提及", [])])):
            self.assertEqual([(row["state"], row["citations"]) for row in result["rows"]], expected)
        self.assertEqual(first["rows"][0]["quote"], "使用 Python 编写报表")
        self.assertEqual(first["rows"][2]["quote"], "")

    def test_skill_labels_are_exactly_deduplicated_in_input_order(self):
        result = self.match("使用 java", " Java ，Java、 JavaScript / java,Python,, Python / ")
        self.assertEqual([row["label"] for row in result["rows"]], ["Java", "JavaScript", "java", "Python"])
        self.assertEqual([row["state"] for row in result["rows"]], ["有原文依据", "未提及", "有原文依据", "未提及"])

    def test_chinese_negation_and_intention(self):
        cases = (
            ("Vue", "没有 Vue 使用经验"), ("Vue", "没有 Vue 经验"), ("Java", "不具备 Java 能力"),
            ("Java", "从未写过 Java"), ("Vue", "Vue 没用过"), ("Java", "暂无相关 Java 经验"),
            ("Java", "没有在项目中使用过 Java"), ("Vue", "Vue 相关经验：无"),
            ("React", "后续计划学习 React"), ("Python", "Python：打算自学"),
        )
        for skill, line in cases:
            with self.subTest(line=line):
                state, quote, citations = service.skill_evidence(skill, line)
                self.assertEqual((state, quote, citations), ("待核实", line, [1]))

    def test_negation_does_not_cross_into_another_clause(self):
        result = self.match("并未使用 Java，但目前正在用 JS\n用 Redis 做缓存并计划学习 Python",
                            "Java, JavaScript, Redis, Python")
        self.assertEqual([(row["state"], row["citations"]) for row in result["rows"]],
                         [("待核实", [1]), ("有原文依据", [1]), ("有原文依据", [2]), ("待核实", [2])])

    def test_conflict_retains_both_sides_with_at_most_three_unique_lines(self):
        resume = "使用 Java，熟悉 Java\nJava 服务\nJava 接口\nJava 组件\n从未使用 Java"
        row = self.match(resume, "Java")["rows"][0]
        self.assertEqual(row["state"], "待核实")
        self.assertEqual(row["citations"], [1, 2, 5])
        self.assertIn("从未使用 Java", row["quote"])
        reversed_row = self.match("没用过 Java\n\n使用 Java", "Java")["rows"][0]
        self.assertEqual((reversed_row["state"], reversed_row["citations"]), ("待核实", [1, 3]))
        same_line = self.match("Java 不熟；曾经使用 Java", "Java")["rows"][0]
        self.assertEqual((same_line["state"], same_line["citations"]), ("待核实", [1]))

    def test_skill_boundaries_and_aliases(self):
        resume = "开发 Node.js 服务，使用 Vue.js、ReactJS 和 MySQL\n给报告接入 PowerBI\n项目负责首屏提速\nC++17 和 C#"
        result = self.match(resume, "Java, JavaScript, NodeJS, Vue, React, SQL, MySQL, Power BI, 页面性能优化, C, C++17, C#")
        self.assertEqual({row["label"]: row["citations"] for row in result["rows"]}, {
            "Java": [], "JavaScript": [], "NodeJS": [1], "Vue": [1], "React": [1], "SQL": [], "MySQL": [1],
            "Power BI": [2], "页面性能优化": [3], "C": [], "C++17": [4], "C#": [4],
        })
        self.assertEqual(service.evidence("Java", "JavaScript: 工具函数\nJava17\nJava_helper"), ("未提及", ""))
        self.assertEqual(service.evidence("JavaScript", "前端使用 js"), ("有原文依据", "前端使用 js"))

    def test_explicit_groups_use_exact_labels_and_deduplicate(self):
        result = self.match("使用 JS、Vue 和 K8s", "JavaScript, TypeScript, Vue, React, Kubernetes, Docker, Python",
                            "熟悉 JS 或 TS；TS 或者 JS；Vue，且掌握 Kubernetes；熟悉 React、Docker 或 Python。")
        self.assertEqual(result["groups"], [
            {"operator": "ANY", "labels": ["JavaScript", "TypeScript"]},
            {"operator": "ALL", "labels": ["Vue", "Kubernetes"]},
            {"operator": "ANY", "labels": ["React", "Docker", "Python"]},
        ])
        self.assertIn("JavaScript 有依据，符合任选条件", result["text"])
        self.assertIn("各项均有依据", result["text"])

    def test_optional_and_all_list_qualifiers(self):
        result = self.match("Vue", "Vue, React, Java, Python, Redis",
                            "Vue，React 中任选其一；同时掌握 Java、Python；Vue 和 Redis 任选一种。")
        self.assertEqual(result["groups"], [
            {"operator": "ANY", "labels": ["Vue", "React"]},
            {"operator": "ALL", "labels": ["Java", "Python"]},
            {"operator": "ANY", "labels": ["Vue", "Redis"]},
        ])

    def test_two_requirements_in_one_sentence(self):
        groups = service.requirement_groups("需要 Vue 或 React，并要求 Java 且 SQL。", ["Vue", "React", "Java", "SQL"])
        self.assertEqual(groups, [
            {"operator": "ANY", "labels": ["Vue", "React"]},
            {"operator": "ALL", "labels": ["Java", "SQL"]},
        ])

    def test_does_not_infer_ambiguous_or_incomplete_groups(self):
        cases = ("Java，Python", "Java/Python", "Java 或（Python 且 Vue）", "Java 和 Python 或 Vue",
                 "Java 或 Python 或 Go", "Go 或 Java 或 Python", "Java 或 Python，或 Go", "Java、Python、Go")
        for requirements in cases:
            with self.subTest(requirements=requirements):
                self.assertEqual(service.requirement_groups(requirements, ["Java", "Python", "Vue"]), [])

    def test_parse_evidence_and_shape_remain_compatible(self):
        self.assertEqual(service.evidence("Java", "使用 Java。"), ("有原文依据", "使用 Java"))
        response = self.client.post("/analyze", json={"mode": "parse", "local_only": True,
                                                     "resume": "使用 JS 开发\n还未接触 Java"})
        self.assertEqual(response.status_code, 200)
        data = response.json()
        self.assertEqual(data["draft"], "使用 JS 开发\n还未接触 Java")
        self.assertEqual(data["text"], "有原文依据的技能 · JavaScript")
        self.assertEqual(set(data["rows"][0]), {"label", "quote"})


if __name__ == "__main__":
    unittest.main()
