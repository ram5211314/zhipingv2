"""Small synthetic regression set for offline evidence retrieval, not a production accuracy estimate."""
import re
import sys
from pathlib import Path

if __file__ != "<stdin>":
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai"))
from service import Input, analyze


FOUND, CHECK, ABSENT = "有原文依据", "待核实", "未提及"
SAMPLES = {
    FOUND: [
        ("Vue", "使用 Vue 开发列表。"), ("SQL", "编写 SQL 报表。"),
        ("Java", "负责 Java 接口。"), ("Python", "使用 Python 核对数据。"),
        ("Redis", "维护 Redis 缓存。"), ("React", "用 React 完成表单。"),
        ("C++", "使用 C++ 编写桌面工具。"), ("Kafka", "采用 Kafka 投递消息。"),
        ("Vue", "使用 Vue3 开发组件。"), ("JavaScript", "编写 JS 脚本。"),
        ("TypeScript", "使用 TS 改写模块。"), ("Kubernetes", "维护 K8s 集群。"),
        ("PostgreSQL", "使用 Postgres 建表。"), ("C#", "用 C Sharp 实现接口。"),
        ("页面性能优化", "负责首屏提速。"), ("Power BI", "使用 PowerBI 搭建看板。"),
    ],
    CHECK: [
        ("Vue", "没有 Vue 经验。"), ("Vue", "没有使用过 Vue。"),
        ("Java", "从未写过 Java。"), ("Python", "计划学习 Python。"),
        ("React", "React 未接触。"), ("SQL", "不熟悉 SQL。"),
        ("Redis", "使用 Redis 开发缓存。\n尚未使用 Redis。"),
        ("Kubernetes", "未使用过 K8s。"),
    ],
    ABSENT: [
        ("Java", "编写 JavaScript 脚本。"), ("SQL", "维护 MySQL 索引。"),
        ("C", "使用 C++。"), ("C", "使用 C#。"), ("Go", "部署 MongoDB。"),
        ("React", "熟悉 Vue。"), ("JS", "接入 Node.js。"), ("Redis", "设计缓存。"),
    ],
}


def evaluate():
    literal_hits = retrieved = correct = positives = cited = false_hits = 0
    failures = []
    for expected, samples in SAMPLES.items():
        for index, (skill, sample) in enumerate(samples, 1):
            content = "虚构项目\n\n" + sample
            data = Input(mode="match", owner_id=31, version=2, resume=content, local_only=True,
                         job={"title": "测试岗位", "skills": skill, "requirements": ""})
            result = analyze(data)
            row, = result["rows"]
            lines = row["citations"]
            if expected == FOUND:
                positives += 1
                literal_hits += bool(re.search(r"(?<![a-z0-9_+#])" + re.escape(skill)
                                               + r"(?![a-z0-9_+#]|[.][a-z])", sample, re.I))
                retrieved += row["state"] == FOUND
            elif row["state"] == FOUND:
                false_hits += 1
            correct += row["state"] == expected
            wanted = [] if expected == ABSENT else list(range(3, 4 + sample.count("\n")))
            cited += lines == wanted
            if lines != wanted or row["state"] != expected:
                failures.append((expected, index, skill, row["state"], lines))
    total = sum(map(len, SAMPLES.values()))
    print(f"Offline fixtures: states={correct}/{total}, citations={cited}/{total}, "
          f"literal positive hits={literal_hits}/{positives}, rule hits={retrieved}/{positives}, "
          f"false positives={false_hits}/{total-positives}")
    assert not failures, failures


if __name__ == "__main__":
    evaluate()
