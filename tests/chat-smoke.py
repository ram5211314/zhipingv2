"""Check the read-only assistant on a disposable stack using demo accounts."""

from contextlib import ExitStack
from datetime import datetime
import json
import os
from pathlib import Path
import runpy
import secrets
import sys
from urllib.parse import urlencode


CHAT = "/ai/chat"
VERIFY = CHAT + "/verify"
PROGRESS = "我的投递进度"
FRONTEND_JOBS = "杭州有哪些前端岗位？"
LATEST_UPDATE = "最近更新是什么时候？"
CITATION_FIELDS = {"kind", "id", "version", "title", "company", "quote", "updatedAt"}
STATUS_LABELS = {"SUBMITTED": "已投递", "VIEWED": "已查看", "INTERVIEW": "面试中",
                 "OFFER": "已录用", "REJECTED": "不合适"}


def reference(citation):
    return {field: citation[field] for field in ("kind", "id", "version")}


def check_answer(answer):
    assert set(answer) == {"text", "source", "progress", "citations"}, "unexpected assistant response fields"
    assert isinstance(answer["text"], str) and answer["text"].strip(), "missing assistant answer"
    source = answer["source"]
    assert isinstance(source, str) and "只读" in source and "本地" in source and "DeepSeek" not in source, (
        "assistant did not use offline rules"
    )
    assert isinstance(answer["citations"], list), "invalid citations"
    by_record = {}
    for citation in answer["citations"]:
        assert set(citation) == CITATION_FIELDS, "unexpected citation fields"
        kind, record_id = citation["kind"], citation["id"]
        assert kind in {"application", "job"} and type(record_id) is int and record_id > 0, "invalid reference ID"
        for field in ("version", "title", "company", "quote", "updatedAt"):
            assert isinstance(citation[field], str) and citation[field].strip(), f"missing citation {field}"
        key = kind, record_id
        assert key not in by_record, "duplicate citation"
        by_record[key] = citation
    assert answer["progress"] is any(kind == "application" for kind, _ in by_record), "incorrect progress flag"
    return by_record


def check_record(citation, row, quote, updated_at):
    assert (citation["title"], citation["company"]) == (row["title"], row["company"]), "incorrect cited record"
    assert datetime.fromisoformat(citation["updatedAt"]) == updated_at, "citation has the wrong update timestamp"
    assert citation["quote"] == quote, "citation does not match the public record"


def exercise(linux):
    tests = Path(__file__).parent
    attachments = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    call, client = attachments["call"], attachments["client"]
    login, publish, wait_for = search["login"], search["publish"], search["wait_for"]
    guest = client()
    owner, _ = login("candidate", "CANDIDATE")
    other, _ = login("demo.jiaqing", "CANDIDATE")
    recruiter, _ = login("qinghe.hr", "RECRUITER")
    admin, _ = login("admin", "ADMIN")
    assert call(owner, "/session")["user"]["id"] != call(other, "/session")["user"]["id"]

    resume = call(owner, "/resume")
    other_resume = call(other, "/resume")
    marker = secrets.token_hex(6)
    internal_note = f"虚构内部备注 chat-note-{marker}"
    review_note = f"虚构审核意见 chat-review-{marker}"
    private_text = {internal_note, review_note}
    for saved in (resume, other_resume):
        assert saved["version"] > 0 and saved["content"].strip(), "missing demo resume"
        private_text.update(line.strip() for line in saved["content"].splitlines() if line.strip())

    def post(session, path, payload, expected):
        try:
            body, headers = call(session, path, "POST", payload, expected, raw=True)
        except AssertionError as error:
            # The shared status assertion includes response bytes.
            details = error.args[0]
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None
        directives = headers.get("Cache-Control", "").lower().split(",")
        assert "no-store" in {directive.strip() for directive in directives}, "assistant response can be cached"
        answer = json.loads(body)
        serialized = json.dumps(answer, ensure_ascii=False)
        assert all(fragment not in serialized for fragment in private_text), "assistant exposed private fixture text"
        return answer

    def chat(session, question, context=None, expected=200):
        payload = {"question": question}
        if context is not None:
            payload["context"] = reference(context)
        result = post(session, CHAT, payload, expected)
        return (result, check_answer(result)) if expected == 200 else None

    def verify(session, *citations, expected=200):
        result = post(session, VERIFY, {"citations": [reference(citation) for citation in citations]}, expected)
        if expected == 200:
            assert result == {"valid": True}, "current references did not verify"

    def approve(job_id):
        result = call(admin, f"/admin/jobs/{job_id}", "PATCH", {"status": "OPEN", "note": review_note})
        assert result["status"] == "OPEN", "fixture approval failed"

    def close(job_id):
        result = call(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})
        assert result["ok"], "could not close fixture job"

    def apply(session, job_id, saved):
        result = call(session, f"/jobs/{job_id}/applications", "POST", {"version": saved["version"]})
        assert result["status"] == "SUBMITTED", "fixture submission failed"
        return result["id"]

    def check_progress(session):
        answer, citations = chat(session, PROGRESS)
        rows = {row["id"]: row for row in call(session, "/applications")}
        assert citations and all(kind == "application" and record_id in rows for kind, record_id in citations), (
            "assistant cited a record outside the candidate's applications"
        )
        for (_, record_id), citation in citations.items():
            row = rows[record_id]
            updated_at = datetime.fromisoformat(row["updated_at"])
            quote = STATUS_LABELS[row["status"]]
            if row["history"]:
                event = row["history"][-1]
                updated_at = max(updated_at, datetime.fromisoformat(event["changed_at"]))
                if event["note"].strip():
                    quote += " · " + event["note"].strip()
            check_record(citation, row, quote, updated_at)
        return answer, citations

    def check_jobs(session, question):
        _, citations = chat(session, question)
        for (kind, record_id), citation in citations.items():
            assert kind == "job", "job listing exposed another kind of record"
            row = call(guest, f"/jobs/{record_id}")
            assert row["status"] == "OPEN", "assistant cited a nonpublic job"
            quote = " · ".join((row["city"], row["salary"], row["skills"]))
            check_record(citation, row, quote, datetime.fromisoformat(row["updated_at"]))
        return citations

    def candidate_state(session):
        workspace = call(session, "/workspace")
        fields = "favorites", "history", "follows", "profile", "files", "interviews", "reports", "messages"
        return call(session, "/applications"), call(session, "/resume"), {key: workspace[key] for key in fields}

    title, other_title = f"虚构前端助手岗位 {marker}", f"虚构前端跨城岗位 {marker}"
    fixture_question = f"杭州有哪些 {marker} 前端岗位？"
    fixture_search = "/jobs/search?" + urlencode({"q": marker})
    with ExitStack() as fixtures:
        job = publish(recruiter, title, skills="React,TypeScript", description="维护虚构的前端组件。")
        fixtures.callback(close, job)
        other_job = publish(recruiter, other_title, city="上海", district="徐汇区", skills="Vue")
        fixtures.callback(close, other_job)
        job_key, other_job_key = ("job", job), ("job", other_job)
        assert not check_jobs(owner, fixture_question), "unapproved fixture job appeared in chat"
        approve(job)
        approve(other_job)
        wait_for("approved assistant fixtures in keyword search",
                 lambda: {job, other_job} <= {row["id"] for row in call(guest, fixture_search)["items"]},
                 timeout=60)
        application_id = apply(owner, job, resume)
        other_application_id = apply(other, other_job, other_resume)
        application_key, other_application_key = ("application", application_id), ("application", other_application_id)
        assert call(recruiter, "/actions/note", "POST", {"application_id": application_id, "content": internal_note})["ok"]
        notes = call(recruiter, "/workspace")["notes"]
        assert any(row["application_id"] == application_id and row["content"] == internal_note for row in notes)

        owner_answer, owner_citations = check_progress(owner)
        other_answer, other_citations = check_progress(other)
        assert other_title not in owner_answer["text"] and title not in other_answer["text"], "cross-account progress"
        submitted = owner_citations[application_key]
        other_submitted = other_citations[other_application_key]

        for session, status in ((guest, 401), (recruiter, 403), (admin, 403)):
            chat(session, PROGRESS, expected=status)
            verify(session, submitted, expected=status)
        verify(owner, submitted)
        verify(other, other_submitted)
        verify(owner, other_submitted, expected=409)
        verify(other, submitted, expected=409)
        chat(other, LATEST_UPDATE, submitted, expected=409)
        forged = submitted | {"version": ("0" if submitted["version"].startswith("1") else "1")
                                         + submitted["version"][1:]}
        verify(owner, forged, expected=409)
        chat(owner, LATEST_UPDATE, forged, expected=409)

        update_path = f"/recruiter/applications/{application_id}"
        advanced = call(recruiter, update_path, "PATCH", {"status": "VIEWED"})
        assert advanced["status"] == "VIEWED", "fixture was not advanced"
        verify(owner, submitted, expected=409)
        chat(owner, LATEST_UPDATE, submitted, expected=409)
        _, updated_citations = check_progress(owner)
        viewed = updated_citations[application_key]
        assert viewed["version"] != submitted["version"], "status change did not invalidate the citation"
        _, context_citations = chat(owner, LATEST_UPDATE, viewed)
        assert context_citations == {application_key: viewed}, "follow-up did not use the selected record"
        frontend = check_jobs(owner, fixture_question)
        assert set(frontend) == {job_key}, "city and role query returned the wrong fixture"
        assert check_jobs(owner, FRONTEND_JOBS), "ordinary front-end question produced no job citations"
        active_jobs = check_jobs(other, "有哪些在招岗位？")
        assert active_jobs, "public job list produced no citations"
        shanghai = check_jobs(other, f"上海有哪些 {marker} 前端岗位？")
        assert set(shanghai) == {other_job_key}, "city and role query returned the wrong Shanghai fixture"
        job_citation = frontend[job_key]
        _, job_context = chat(owner, LATEST_UPDATE, job_citation)
        assert job_context == {job_key: job_citation}, "job follow-up did not use the selected record"
        verify(owner, viewed, job_citation)
        verify(other, job_citation, expected=409)
        other_job_citation = check_jobs(other, fixture_question)[job_key]
        verify(other, other_job_citation)
        verify(owner, viewed, other_job_citation, expected=409)

        before = candidate_state(owner), candidate_state(other)
        for question in ("帮我投递", "为什么没有录用我"):
            _, citations = chat(owner, question)
            assert not citations, f"unsupported question received citations: {question}"
        unsupported, citations = chat(owner, "天气如何")
        assert not citations and "依据" in unsupported["text"], "assistant gave an answer without evidence"
        _, citations = chat(other, "帮我投递", other_job_citation)
        assert not citations, "a valid job context bypassed the read-only boundary"
        assert (candidate_state(owner), candidate_state(other)) == before, "assistant changed candidate records"
        print("PASS offline citation grounding, role and account scope, freshness and read-only behavior", flush=True)

        close(job)
        call(guest, f"/jobs/{job}", expected=404)
        assert not check_jobs(owner, fixture_question), "assistant cited a closed job"
        verify(owner, job_citation, expected=409)
        chat(owner, LATEST_UPDATE, job_citation, expected=409)
        verify(owner, viewed)
        print("PASS closed jobs disappear immediately and previous job citations expire", flush=True)

        if linux:
            compose = attachments["compose"]
            try:
                compose("stop", "-t", "10", "ai")
                chat(owner, PROGRESS, expected=503)
            finally:
                compose("start", "ai")

                def recovered():
                    try:
                        _, citations = chat(owner, PROGRESS)
                    except AssertionError as error:
                        if error.args == (("POST", CHAT, 503, 200),):
                            return False
                        raise
                    return citations.get(application_key) == viewed

                wait_for("assistant recovery after AI restart", recovered)
            print("PASS assistant reports outage and recovers after AI restart", flush=True)


def main():
    linux = sys.platform == "linux" and os.getenv("GITHUB_ACTIONS") == "true" and os.getenv("RUNNER_OS") == "Linux"
    windows = sys.platform == "win32" and os.getenv("ZHIPING_CHAT_FIXTURE") == "1"
    if not (linux or windows):
        raise SystemExit("Use disposable Linux Actions or set ZHIPING_CHAT_FIXTURE=1 on an isolated Windows copy.")
    exercise(linux)


if __name__ == "__main__":
    main()
