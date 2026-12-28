"""Exercise simulated interviews on a disposable stack with offline AI."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import os
from pathlib import Path
import runpy
import secrets
from threading import Barrier


INTERVIEW = "/ai/interview"
RESPONSE_FIELDS = {
    "session_id", "revision", "resume_version", "attachment", "title", "plan", "index",
    "followup", "next", "complete", "history", "report",
}
TURN_FIELDS = {"index", "followup", "prompt", "answer", "feedback"}


def nonempty(value):
    return isinstance(value, str) and bool(value.strip())


def check_state(state):
    assert set(state) == RESPONSE_FIELDS, "unexpected interview response fields"
    assert nonempty(state["session_id"]) and nonempty(state["title"]), "missing session or title"
    version = state["resume_version"]
    assert version is None or (type(version) is int and version > 0), "invalid resume version"
    assert type(state["attachment"]) is bool, "invalid attachment flag"
    assert type(state["complete"]) is bool and type(state["followup"]) is bool, "invalid turn flags"
    assert type(state["index"]) is int and 1 <= state["index"] <= 3, "invalid question number"
    assert isinstance(state["plan"], list) and len(state["plan"]) == 3, "expected a three-topic plan"
    assert all(map(nonempty, state["plan"])), "missing plan topic"
    history = state["history"]
    assert isinstance(history, list) and len(history) <= 6, "invalid practice history"
    assert type(state["revision"]) is int and state["revision"] == len(history), "revision differs from history"
    for turn in history:
        assert set(turn) == TURN_FIELDS, "unexpected interview history fields"
        assert type(turn["index"]) is int and 1 <= turn["index"] <= 3, "invalid history question number"
        assert type(turn["followup"]) is bool, "invalid history follow-up flag"
        assert all(nonempty(turn[field]) for field in ("prompt", "answer", "feedback")), "incomplete history turn"
    report = state["report"]
    if state["complete"]:
        assert state["next"] == "" and state["index"] == 3, "completed session still has a pending question"
        assert isinstance(report, dict) and set(report) == {"summary", "strengths", "suggestions"}, "invalid report"
        assert nonempty(report["summary"]), "missing report summary"
        for field in ("strengths", "suggestions"):
            assert isinstance(report[field], list) and all(map(nonempty, report[field])), f"invalid report {field}"
    else:
        assert nonempty(state["next"]) and report is None, "unfinished session has an invalid question or report"


def check_initial(state, title, version, attachment):
    assert (state["title"], state["resume_version"], state["attachment"]) == (title, version, attachment), (
        "practice did not use the selected application snapshot")
    assert (state["index"], state["followup"], state["revision"], state["complete"]) == (1, False, 0, False), (
        "practice did not start at the first main question")


def check_advance(before, after, answer, next_turn):
    for field in ("session_id", "title", "resume_version", "attachment", "plan"):
        assert after[field] == before[field], f"an answer changed {field}"
    assert after["revision"] == before["revision"] + 1, "answer did not advance exactly one revision"
    assert after["history"][:-1] == before["history"], "answer rewrote prior turns"
    turn = after["history"][-1]
    assert (turn["index"], turn["followup"], turn["prompt"], turn["answer"]) == (
        before["index"], before["followup"], before["next"], answer), "history does not match the answered question"
    if next_turn is None:
        assert after["complete"], "final answer did not complete practice"
    else:
        assert not after["complete"] and (after["index"], after["followup"]) == next_turn, "unexpected next turn"


def revision_payload(application, state):
    return {"application_id": application, "session_id": state["session_id"], "revision": state["revision"]}


def concurrently(operation, inputs):
    ready = Barrier(len(inputs))

    def start(value):
        ready.wait(timeout=10)
        return operation(value)

    with ThreadPoolExecutor(max_workers=len(inputs)) as pool:
        return list(pool.map(start, inputs))


def exercise(docker):
    tests = Path(__file__).parent
    attachments = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    call, client, upload, compose = (attachments[name] for name in ("call", "client", "upload", "compose"))
    login, publish, approve, wait_for = (search[name] for name in ("login", "publish", "approve", "wait_for"))
    guest = client()
    owner, _ = login("candidate", "CANDIDATE")
    browser, _ = login("candidate", "CANDIDATE")
    other, _ = login("demo.jiaqing", "CANDIDATE")
    recruiter, _ = login("qinghe.hr", "RECRUITER")
    admin, _ = login("admin", "ADMIN")

    marker = secrets.token_hex(6)
    title = f"虚构面试练习岗位 {marker}"
    attachment_title = f"虚构面试附件岗位 {marker}"
    filename = f"fictional-practice-{marker}.txt"
    resume = call(owner, "/resume")
    assert resume["version"] > 0 and nonempty(resume["content"]), "demo candidate needs an online resume"
    original_resume = resume["content"]
    snapshot_resume = f"虚构投递简历，使用 TypeScript 维护报名页面 {marker}"
    changed_resume = f"虚构新版简历，使用 React 维护报名页面 {marker}"
    attachment_text = f"虚构附件内文，不能进入练习上下文 {marker}"
    private_fragments = (snapshot_resume, changed_resume, attachment_text, filename)

    def post(session, payload, expected=200):
        try:
            body, headers = call(session, INTERVIEW, "POST", payload, expected, raw=True)
        except AssertionError as error:
            # The shared helper includes response bytes in status failures.
            details, = error.args
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None
        directives = {value.strip() for value in headers.get("Cache-Control", "").lower().split(",")}
        assert "no-store" in directives, "private interview response can be cached"
        state = json.loads(body)
        serialized = json.dumps(state, ensure_ascii=False)
        assert all(fragment not in serialized for fragment in private_fragments), "interview exposed raw resume data"
        if expected == 200:
            check_state(state)
        return state

    def close(job):
        result = call(recruiter, "/actions/jobStatus", "POST", {"id": job, "status": "CLOSED"})
        assert result["ok"], "could not close the fixture job"

    def apply(session, job, submission):
        result = call(session, f"/jobs/{job}/applications", "POST", submission)
        assert result["status"] == "SUBMITTED", "could not submit the fixture application"
        return result["id"]

    def save_resume(content, version):
        saved = call(owner, "/resume", "PUT", {"content": content, "version": version})
        assert (saved["content"], saved["version"]) == (content, version + 1), "could not save the fixture resume"
        return saved["version"]

    def restore_resume():
        save_resume(original_resume, call(owner, "/resume")["version"])

    def recruitment_records(jobs):
        records = []
        for session in (owner, other):
            workspace = call(session, "/workspace")
            records.extend((call(session, "/applications"), call(session, "/resume")))
            records.extend(workspace[field] for field in ("interviews", "reports", "messages", "files"))
        records.extend(call(recruiter, f"/recruiter/applications?job_id={job}") for job in jobs)
        staff_workspace = call(recruiter, "/workspace")
        records.extend(staff_workspace[field] for field in ("interviews", "notes"))
        return records

    def contend(candidate_request):
        session, payload = candidate_request
        try:
            return post(session, payload)
        except AssertionError as error:
            if error.args == (("POST", INTERVIEW, 409, 200),):
                post(session, payload, 409)
                return None
            raise

    with ExitStack() as fixtures:
        job = publish(recruiter, title, skills="React,TypeScript", description="维护虚构报名系统。")
        fixtures.callback(close, job)
        attachment_job = publish(recruiter, attachment_title, skills="SQL", description="维护虚构数据统计。")
        fixtures.callback(close, attachment_job)
        jobs = (job, attachment_job)
        for fixture_job in jobs:
            approve(admin, fixture_job)

        version = save_resume(snapshot_resume, resume["version"])
        fixtures.callback(restore_resume)
        application = apply(owner, job, {"version": version})
        other_resume = call(other, "/resume")
        other_application = apply(other, job, {"version": other_resume["version"]})
        file_id = upload(owner, filename, attachment_text.encode())
        attachment_application = apply(owner, attachment_job, {"file_id": file_id})
        save_resume(changed_resume, version)
        before = recruitment_records(jobs)

        open_primary = {"application_id": application}
        open_attachment = {"application_id": attachment_application}
        open_other = {"application_id": other_application}
        for session, status in ((guest, 401), (recruiter, 403), (admin, 403), (other, 404)):
            post(session, open_primary, status)
        post(owner, open_other, 404)

        initial, same_initial = concurrently(lambda session: post(session, open_primary), (owner, browser))
        check_initial(initial, title, version, False)
        assert same_initial == initial, "concurrent opens created separate sessions"
        assert "TypeScript" in initial["next"] and "React" not in initial["next"], (
            "first question used the current resume instead of the TypeScript application snapshot")
        attachment = post(owner, open_attachment)
        check_initial(attachment, attachment_title, None, True)
        assert attachment["session_id"] != initial["session_id"], "separate applications share one interview"

        current = revision_payload(application, initial)
        post(other, current | {"answer": "还不清楚"}, 404)
        post(owner, current | {"restart": True}, 409)
        post(owner, current | {"answer": "还不清楚", "revision": 1}, 409)
        post(owner, current | {"application_id": attachment_application, "answer": "还不清楚"}, 409)
        for invalid in (
            {}, open_primary | {"title": "伪造标题"}, open_primary | {"session_id": initial["session_id"]},
            current | {"answer": " \n\t"}, current | {"answer": "答" * 1501},
            current | {"answer": "还不清楚", "index": 2}, current | {"answer": "还不清楚", "restart": True},
        ):
            post(owner, invalid, 400)
        assert post(owner, open_primary) == initial, "rejected requests changed the session"
        print("PASS role, account and application scope, validation, snapshot and attachment modes", flush=True)

        answers = ("还不清楚", "Vue Java 123456")
        submissions = [current | {"answer": answer} for answer in answers]
        results = concurrently(contend, ((owner, submissions[0]), (browser, submissions[1])))
        assert sum(result is not None for result in results) == 1, "competing answers did not commit exactly once"
        winner = 0 if results[0] is not None else 1
        first_answer, first_result = submissions[winner], results[winner]
        check_advance(initial, first_result, answers[winner], (1, True))
        assert post(browser, first_answer) == first_result, "retry changed a committed answer"
        assert post(browser, open_primary) == first_result, "another browser did not resume the committed state"

        def advance(state, answer, next_turn):
            payload = revision_payload(application, state) | {"answer": answer}
            result = post(owner, payload)
            check_advance(state, result, answer, next_turn)
            return result, payload

        if docker:
            try:
                compose("stop", "-t", "10", "ai")
                post(owner, revision_payload(application, first_result) | {"answer": "还不清楚"}, 503)
                post(other, open_other, 503)
                assert post(browser, open_primary) == first_result, "outage lost the persisted turn"
                assert post(browser, first_answer) == first_result, "outage prevented a committed retry"
            finally:
                compose("start", "ai")

            def recovered():
                try:
                    return advance(first_result, "还不清楚", (2, False))
                except AssertionError as error:
                    if error.args == (("POST", INTERVIEW, 503, 200),):
                        return None
                    raise

            state, _ = wait_for("interview advance after AI recovery", recovered, timeout=60)
            print("PASS AI outage preserves practice and retries the failed turn after recovery", flush=True)
        else:
            state, _ = advance(first_result, "还不清楚", (2, False))

        post(browser, first_answer, 409)
        other_state = post(other, open_other)
        check_initial(other_state, title, other_resume["version"], False)
        assert other_state["session_id"] != initial["session_id"], "separate accounts share one interview"
        assert post(owner, open_attachment) == attachment, "answers changed practice for another application"

        tradeoff = "我比较了提交锁和服务端幂等方案。我选择了服务端幂等，因为网络重试会绕过前端限制。"
        for answer, next_turn in (("还不清楚", (2, True)), (tradeoff, (3, False)),
                                  ("还不清楚", (3, True)), ("还不清楚", None)):
            state, last_answer = advance(state, answer, next_turn)
        assert [(turn["index"], turn["followup"]) for turn in state["history"]] == [
            (1, False), (1, True), (2, False), (2, True), (3, False), (3, True),
        ], "completion did not preserve three questions and their single follow-ups"
        assert state["report"]["strengths"] and state["report"]["suggestions"], "report missed positive and corrective feedback"
        assert post(browser, last_answer) == state, "final answer replay changed the completed report"
        assert post(browser, open_primary) == state, "completed report did not survive resuming in another browser"
        post(owner, revision_payload(application, state) | {"answer": "再回答一次"}, 409)
        post(owner, last_answer | {"restart": True, "answer": None}, 400)
        post(owner, revision_payload(application, state) | {"revision": state["revision"] - 1, "restart": True}, 409)

        restart = revision_payload(application, state) | {"restart": True}
        restarted = post(owner, restart)
        check_initial(restarted, title, version, False)
        assert restarted["session_id"] != state["session_id"], "restart reused the completed session ID"
        post(browser, last_answer, 409)
        post(browser, restart, 409)
        assert post(browser, open_primary) == restarted, "stale requests changed the restarted session"
        assert restarted["next"] == initial["next"], "restart used a different resume snapshot"
        detailed = "在报名系统项目中，表单会被重复提交。我负责提交流程，在按钮点击后加了提交锁，并在接口失败时释放锁。"
        advance(restarted, detailed.ljust(1500, "答"), (2, False))
        assert recruitment_records(jobs) == before, "practice changed recruitment, resume or workspace records"
        print("PASS concurrent turns, replay, resume, report and restart without recruitment changes", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--docker", action="store_true", help="stop and restart AI on the disposable Compose stack")
    options = parser.parse_args()
    github_linux = os.getenv("GITHUB_ACTIONS") == "true" and os.getenv("RUNNER_OS") == "Linux"
    if not github_linux and os.getenv("ZHIPING_INTERVIEW_FIXTURE") != "1":
        parser.error("use disposable Linux Actions or set ZHIPING_INTERVIEW_FIXTURE=1 on an isolated offline stack")
    exercise(options.docker)


if __name__ == "__main__":
    main()
