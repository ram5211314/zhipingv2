"""Check application routing, idempotency and recovery on the disposable Linux Actions stack."""

from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import os
from pathlib import Path
import runpy
import secrets
from threading import Barrier
from urllib.parse import urlencode


PORT = 8098
SERVICE = "applications-service"
DATABASE = "database"
RESUMES = "resumes-service"
APPLICANTS = "/recruiter/applications"


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    attachments = runpy.run_path(str(tests / "attachments-smoke.py"))
    directory = runpy.run_path(str(tests / "principals-smoke.py"))
    jobs = runpy.run_path(str(tests / "jobs-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    call, client, compose, upload = (attachments[name] for name in ("call", "client", "compose", "upload"))
    registered, check_internal_access = (directory[name] for name in ("registered", "check_internal_access"))
    wait_for, publish, approve = (search[name] for name in ("wait_for", "publish", "approve"))

    def request(session, path, method="GET", payload=None, expected=200, *, raw=False):
        try:
            return call(session, path, method, payload, expected, raw=raw)
        except AssertionError as error:
            # The shared client includes a response body in status failures.
            details = error.args[0]
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None

    def login(username, role):
        session = client()
        account = request(session, "/session", "POST", {"username": username, "password": "demo-zhire"})["user"]
        assert account["id"] and account["role"] == role, "unexpected fixture account"
        return session, account

    def routed(session, path, source, method="GET", payload=None):
        body, headers = request(session, path, method, payload, raw=True)
        assert headers.get("X-Application-Source") == source, f"unexpected application source for {method}"
        if method == "GET" and path.startswith(APPLICANTS):
            assert headers.get("X-Resume-Source") == RESUMES, "application routing changed the resume source"
        return json.loads(body)

    def wait_for_service(session):
        wait_for("healthy applications registration in Nacos", lambda: registered(compose, "applications", PORT))
        wait_for("candidate list using applications service",
                 lambda: request(session, "/applications", raw=True)[1].get("X-Application-Source") == SERVICE)

    def close_job(job_id):
        result = request(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})
        assert result["ok"], "could not close the fixture job"

    def apply(session, job_id, payload, source, status="SUBMITTED"):
        result = routed(session, f"/jobs/{job_id}/applications", source, "POST", payload)
        assert result["id"] and result["status"] == status, "unexpected application result"
        return result["id"]

    def advance(session, application_id, status, source):
        result = routed(session, f"{APPLICANTS}/{application_id}", source, "PATCH", {"status": status})
        assert result["status"] == status, "unexpected application status after update"

    def save_resume(content, previous_version):
        result = request(owner, "/resume", "PUT", {"content": content, "version": previous_version})
        assert (result["content"], result["version"]) == (content, previous_version + 1), "resume save failed"
        return result["version"]

    guest = client()
    admin, _ = login("admin", "ADMIN")
    owner, owner_account = login("candidate", "CANDIDATE")
    retry, retry_account = login("candidate", "CANDIDATE")
    other, other_account = login("demo.jiaqing", "CANDIDATE")
    recruiter, recruiter_account = login("qinghe.hr", "RECRUITER")
    outsider, outsider_account = login("xinghe.hr", "RECRUITER")
    owner_id, other_id = owner_account["id"], other_account["id"]
    company_id, outsider_company_id = recruiter_account["companyId"], outsider_account["companyId"]
    assert owner_id == retry_account["id"] and owner_id != other_id, "invalid candidate fixtures"
    assert company_id and outsider_company_id and company_id != outsider_company_id, "invalid recruiter fixtures"

    wait_for_service(owner)
    wait_for("online resumes service",
             lambda: request(owner, "/resume", raw=True)[1].get("X-Resume-Source") == RESUMES)
    check_internal_access(compose, "applications", PORT, f"/internal/applications/candidates/{owner_id}")
    request(guest, "/applications", expected=401)
    request(guest, APPLICANTS, expected=401)
    request(recruiter, "/applications", expected=403)
    request(owner, APPLICANTS, expected=403)
    print("PASS applications registration, internal authorization and gateway role checks", flush=True)

    marker = secrets.token_hex(6)
    first_title, second_title = f"虚构投递验收职位甲 {marker}", f"虚构投递验收职位乙 {marker}"
    original, edited = f"虚构在线简历原稿 {marker}", f"虚构在线简历修改稿 {marker}"
    version = save_resume(original, request(owner, "/resume")["version"])
    file_name = f"application-{marker}.txt"
    file_content = "投递服务验收使用的虚构附件。".encode()
    try:
        file_id = upload(other, file_name, file_content)
    except AssertionError:
        raise AssertionError("could not upload the synthetic fixture attachment") from None

    with ExitStack() as fixtures:
        job_id = publish(recruiter, first_title)
        fixtures.callback(close_job, job_id)
        second_job_id = publish(recruiter, second_title)
        fixtures.callback(close_job, second_job_id)
        apply_path = f"/jobs/{job_id}/applications"
        request(owner, apply_path, "POST", {"version": version}, expected=409)
        for fixture_job in (job_id, second_job_id):
            approve(admin, fixture_job)
            assert jobs["public_ids"]([request(guest, f"/jobs/{fixture_job}")]) == [fixture_job], "job not open"

        def submit(session):
            return apply(session, job_id, {"version": version}, SERVICE)

        starting_line = Barrier(2)

        def concurrent_submit(session):
            starting_line.wait(timeout=10)
            return submit(session)

        with ThreadPoolExecutor(max_workers=2) as pool:
            application_id, concurrent_id = pool.map(concurrent_submit, (owner, retry))
        assert application_id == concurrent_id, "concurrent submissions created separate applications"
        assert submit(owner) == application_id, "repeated submission changed the application ID"
        update_path = f"{APPLICANTS}/{application_id}"

        def candidate_list(session, foreign_candidate, source, expected):
            path = "/applications?" + urlencode({"candidate_id": foreign_candidate})
            rows = routed(session, path, source)
            assert all("resume_snapshot" not in row for row in rows), "candidate list exposes resume snapshots"
            fixture_rows = [row for row in rows if row["job_id"] in (job_id, second_job_id)]
            assert len(fixture_rows) == len(expected), "candidate list duplicated, lost or exposed an application"
            for row in fixture_rows:
                assert row["id"] in expected, "candidate list crossed account scope"
                assert [event["status"] for event in row["history"]] == expected[row["id"]], (
                    "candidate history duplicated or lost a transition")
                assert row["status"] == expected[row["id"]][-1], "candidate status differs from history"
                assert all(event["application_id"] == row["id"] for event in row["history"]), (
                    "candidate history includes another application's events")

        def applicants(session, company, source, **filters):
            rows = routed(session, APPLICANTS + "?" + urlencode(filters), source)
            assert all(row["company_id"] == company for row in rows), "recruiter list crossed company scope"
            for key in ("job_id", "status"):
                if key in filters:
                    assert all(row[key] == filters[key] for row in rows), "recruiter filter returned unrelated records"
            return rows

        def check_primary(source, stages):
            candidate_list(owner, other_id, source, {application_id: stages})
            rows = applicants(recruiter, company_id, source, job_id=job_id)
            assert [row["id"] for row in rows] == [application_id], "job filter did not return exactly one application"
            row = rows[0]
            assert (row["status"], row["candidate_id"]) == (stages[-1], owner_id), "incorrect recruiter application"
            assert (row["resume_snapshot"], row["resume_version"], row["file_id"], row["file_name"]) == (
                original, version, None, None), "original application resume snapshot changed"
            filtered = applicants(recruiter, company_id, source, status=stages[-1])
            assert sum(row["id"] == application_id for row in filtered) == 1, "status filter lost the application"
            assert not applicants(outsider, outsider_company_id, source, job_id=job_id, company_id=company_id), (
                "other company accessed a fixture application")
            request(outsider, update_path, "PATCH", {"status": "VIEWED"}, expected=404)

        def check_secondary(source):
            candidate_list(other, owner_id, source, {outage_id: ["SUBMITTED"]})
            rows = applicants(recruiter, company_id, source, job_id=second_job_id, status="SUBMITTED")
            assert [row["id"] for row in rows] == [outage_id], "combined filters lost the outage application"
            row = rows[0]
            assert row["candidate_id"] == other_id, "outage application has the wrong candidate"
            assert (row["resume_snapshot"], row["resume_version"], row["file_id"], row["file_name"]) == (
                "附件简历：" + file_name, None, file_id, file_name), "outage attachment snapshot changed"
            assert not applicants(recruiter, company_id, source, job_id=job_id, status="SUBMITTED"), (
                "combined filters matched the wrong status or job")
            path = f"/applications/{outage_id}/file"
            request(owner, path, expected=404)
            request(outsider, path, expected=404)
            for session in (other, recruiter):
                assert request(session, path, raw=True)[0] == file_content, "outage attachment is unavailable"

        def notices(session, expected):
            rows = [row for row in request(session, "/workspace")["notices"] if marker in row["content"]]
            observed = Counter(row["content"] for row in rows)
            wanted = Counter(expected)
            assert not (observed - wanted), "unexpected or repeated fixture notification"
            return observed == wanted

        request(other, update_path, "PATCH", {"status": "VIEWED"}, expected=403)
        request(recruiter, update_path, "PATCH", {"status": "OFFER"}, expected=409)
        check_primary(SERVICE, ["SUBMITTED"])
        candidate_list(other, owner_id, SERVICE, {})
        edited_version = save_resume(edited, version)
        assert apply(owner, job_id, {"version": edited_version}, SERVICE) == application_id, "updated resume created a duplicate"
        advance(recruiter, application_id, "VIEWED", SERVICE)
        advance(recruiter, application_id, "VIEWED", SERVICE)
        check_primary(SERVICE, ["SUBMITTED", "VIEWED"])
        print("PASS concurrent and repeated submissions, scoped lists and filters, immutable snapshot and VIEWED replay",
              flush=True)

        final_stages = ["SUBMITTED", "VIEWED", "REJECTED"]
        try:
            compose("stop", "-t", "10", "applications")
            check_primary(DATABASE, ["SUBMITTED", "VIEWED"])
            outage_id = apply(other, second_job_id, {"file_id": file_id}, DATABASE)
            assert apply(other, second_job_id, {"file_id": file_id}, DATABASE) == outage_id, "outage submission duplicated"
            advance(recruiter, application_id, "REJECTED", DATABASE)
            advance(recruiter, application_id, "REJECTED", DATABASE)
            request(recruiter, update_path, "PATCH", {"status": "VIEWED"}, expected=409)
            assert apply(owner, job_id, {"version": edited_version}, DATABASE, "REJECTED") == application_id, (
                "submission replay reopened a rejected application")
            check_primary(DATABASE, final_stages)
            check_secondary(DATABASE)
            print("PASS applications-only database fallback, outage writes and terminal status protection", flush=True)
        finally:
            compose("start", "applications")

        wait_for_service(owner)
        advance(recruiter, application_id, "REJECTED", SERVICE)
        request(recruiter, update_path, "PATCH", {"status": "OFFER"}, expected=409)
        assert apply(other, second_job_id, {"file_id": file_id}, SERVICE) == outage_id, "recovery lost the outage submission"
        check_primary(SERVICE, final_stages)
        check_secondary(SERVICE)

        expected_notices = (
            (owner, [f"你已成功投递「{first_title}」", f"「{first_title}」招聘方已查看简历", f"「{first_title}」本次投递已结束"]),
            (other, [f"你已成功投递「{second_title}」"]),
            (recruiter, [text for title in (first_title, second_title) for text in (
                f"「{title}」已审核，详情可在职位管理中查看", f"「{title}」收到一份新投递")]),
        )
        def fixture_notices_drained():
            # Delivery and dequeue commit together. Wait for any delayed duplicates before counting.
            remaining = compose(
                "exec", "-T", "db", "sh", "-ec",
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE" -e "$1"',
                "notice-fixture", f"select count(*) from notice_tasks where content like '%{marker}%'",
            )
            return remaining == "0"

        wait_for("delivery of all queued fixture notifications", fixture_notices_drained)
        for session, texts in expected_notices:
            assert notices(session, texts), "expected fixture notification was not delivered"
        assert notices(outsider, []), "another company received fixture notifications"
        print("PASS applications service recovery, preserved application history and single notification delivery",
              flush=True)


if __name__ == "__main__":
    main()
