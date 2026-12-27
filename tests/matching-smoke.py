"""Check offline skill matching using synthetic accounts on a disposable stack."""

import json
import os
from pathlib import Path
import runpy
import secrets


SUPPORTED = "有原文依据"
VERIFY = "待核实"
MISSING = "未提及"
REQUIREMENTS = "需要 Vue 或 React，并要求 Java 且 SQL。"


def check_match(result, title, resume, rows, any_state, all_state, private_markers):
    assert set(result) == {"title", "requirements", "source", "text", "version", "rows", "groups"}, (
        "unexpected fields in matching response"
    )
    assert result["title"] == title and result["requirements"] == REQUIREMENTS, "incorrect public job details"
    assert result["source"] == "本地规则分析", "matching did not report the offline source"
    assert type(result["version"]) is int and result["version"] == resume["version"], "incorrect resume version"
    assert isinstance(result["text"], str) and result["text"].strip(), "missing match summary"
    serialized = json.dumps(result, ensure_ascii=False)
    encoded_resume = json.dumps(resume["content"], ensure_ascii=False)[1:-1]
    assert encoded_resume not in serialized, "match returned the complete resume"
    assert all(marker not in serialized for marker in private_markers), "match returned unrelated resume text"

    lines = resume["content"].split("\n")
    assert len(result["rows"]) == len(rows), "unexpected number of skill rows"
    by_skill = {row["label"]: row for row in result["rows"]}
    assert by_skill.keys() == rows.keys(), "unexpected or duplicate skill labels"
    for label, (state, expected_lines) in rows.items():
        row = by_skill[label]
        assert set(row) == {"label", "state", "quote", "citations"}, "unexpected fields in a skill row"
        assert row["state"] == state, f"wrong state for {label}"
        assert isinstance(row["quote"], str) and isinstance(row["citations"], list), "invalid skill evidence"
        if state == MISSING:
            assert row["citations"] == [], f"unmentioned skill {label} has citations"
            continue

        cited_lines = set()
        for citation in row["citations"]:
            assert set(citation) == {"line", "quote"}, "unexpected fields in a citation"
            line, quote = citation["line"], citation["quote"]
            assert type(line) is int and 1 <= line <= len(lines), f"invalid line number for {label}"
            assert isinstance(quote, str) and quote.strip() and quote in lines[line - 1], (
                f"citation for {label} does not match the stored line"
            )
            cited_lines.add(line)
        assert cited_lines == expected_lines, f"incorrect citations for {label}"
        assert row["quote"].strip() and any(row["quote"] in lines[line - 1] for line in cited_lines), (
            f"display quote for {label} does not match the stored evidence"
        )

    groups = result["groups"]
    expected_groups = {
        ("ANY", frozenset({"Vue", "React"})): any_state,
        ("ALL", frozenset({"Java", "SQL"})): all_state,
    }
    assert len(groups) == len(expected_groups), "unexpected number of skill groups"
    actual_groups = {}
    for group in groups:
        assert set(group) == {"operator", "labels", "state"}, "unexpected fields in a skill group"
        assert isinstance(group["labels"], list) and len(group["labels"]) == 2, "invalid group labels"
        actual_groups[(group["operator"], frozenset(group["labels"]))] = group["state"]
    assert actual_groups == expected_groups, "incorrect alternatives or combined requirements"


def main():
    github_linux = os.getenv("GITHUB_ACTIONS") == "true" and os.getenv("RUNNER_OS") == "Linux"
    if not github_linux and os.getenv("ZHIPING_MATCH_FIXTURE") != "1":
        raise SystemExit("Use disposable Linux Actions or set ZHIPING_MATCH_FIXTURE=1 for an isolated local stack.")

    tests = Path(__file__).parent
    attachments = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    call, client = attachments["call"], attachments["client"]
    publish, approve = search["publish"], search["approve"]

    def request(session, path, method="GET", payload=None, expected=200):
        try:
            body, _ = call(session, path, method, payload, expected, raw=True)
        except AssertionError as error:
            # Shared status failures include response bytes, which can contain resume text.
            details = error.args[0]
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None
        if expected >= 400:
            return None
        try:
            return json.loads(body)
        except ValueError:
            raise AssertionError("expected a JSON response") from None

    def login(username, role):
        session = client()
        user = request(session, "/session", "POST", {"username": username, "password": "demo-zhire"})["user"]
        assert user["id"] and user["role"] == role, "incorrect fixture account"
        return session, user["id"]

    def save(session, content, previous):
        stored = request(session, "/resume", "PUT", {"content": content, "version": previous})
        assert stored["content"] == content, "fixture resume content changed during save"
        assert stored["version"] == previous + 1, "fixture resume version did not advance"
        return stored

    guest = client()
    candidate, candidate_id = login("candidate", "CANDIDATE")
    other, other_id = login("demo.jiaqing", "CANDIDATE")
    recruiter, _ = login("qinghe.hr", "RECRUITER")
    admin, _ = login("admin", "ADMIN")
    assert candidate_id != other_id, "fixture candidates must have distinct accounts"

    marker = secrets.token_hex(6)
    private_markers = [f"fixture-{revision}-{marker}" for revision in ("first", "second", "other", "forged")]
    first_marker, second_marker, other_marker, forged_marker = private_markers
    first = "\n".join((f"虚构标识 {first_marker}", "负责 Vue 组件开发，没有接触 React。", "",
                       "使用 Java 开发虚构服务。", "用 JavaScript 做练习。"))
    second = "\n".join((f"虚构标识 {second_marker}", "使用 SQL 完成虚构报表。", "",
                        "使用 React 实现虚构表单。", "", "使用 Java 实现虚构接口。"))
    other_content = "\n".join((f"虚构标识 {other_marker}", "未接触 Vue。", "用 JavaScript 做练习。"))

    title = f"技能匹配虚构岗位 {marker}"
    job_id = publish(recruiter, title, skills="Vue,React,Java,SQL", requirements=REQUIREMENTS,
                     description="用于核对技能依据的虚构岗位。")
    detail_path = f"/jobs/{job_id}"

    def match(session, expected=200, **extra):
        return request(session, "/ai/match", "POST", {"job_id": job_id, **extra}, expected)

    try:
        first_saved = save(candidate, first, request(candidate, "/resume")["version"])
        request(guest, detail_path, expected=404)
        match(candidate, 404)
        approve(admin, job_id)
        detail = request(guest, detail_path)
        assert detail["title"] == title and detail["status"] == "OPEN", "fixture job is not public"
        match(guest, 401)
        match(admin, 403)
        match(recruiter, 403)
        request(candidate, "/ai/match", "POST", {"owner_id": other_id}, 400)

        other_saved = save(other, other_content, request(other, "/resume")["version"])
        first_rows = {"Vue": (SUPPORTED, {2}), "React": (VERIFY, {2}),
                      "Java": (SUPPORTED, {4}), "SQL": (MISSING, set())}
        baseline = match(candidate)
        check_match(baseline, title, first_saved, first_rows, SUPPORTED, VERIFY, private_markers)
        forged = match(candidate, owner_id=other_id, resume=f"使用 SQL。{forged_marker}",
                       version=first_saved["version"] + 100)
        assert forged == baseline, "caller-supplied resume, version or owner changed the result"

        second_saved = save(candidate, second, first_saved["version"])
        second_rows = {"Vue": (MISSING, set()), "React": (SUPPORTED, {4}),
                       "Java": (SUPPORTED, {6}), "SQL": (SUPPORTED, {2})}
        check_match(match(candidate, version=first_saved["version"]), title, second_saved,
                    second_rows, SUPPORTED, SUPPORTED, private_markers)

        other_rows = {"Vue": (VERIFY, {2}), "React": (MISSING, set()),
                      "Java": (MISSING, set()), "SQL": (MISSING, set())}
        check_match(match(other, owner_id=candidate_id, resume=second, version=second_saved["version"]),
                    title, other_saved, other_rows, VERIFY, MISSING, private_markers)
    finally:
        closed = request(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})
        assert closed["ok"], "could not close the fixture job"

    request(guest, detail_path, expected=404)
    match(candidate, 404)
    print("PASS offline matching, current resume versions, citation accuracy, skill groups and access scope", flush=True)


if __name__ == "__main__":
    main()
