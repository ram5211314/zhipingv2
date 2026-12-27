"""Exercise private resume reads and their fallback on the disposable Actions stack."""

from contextlib import ExitStack
import json
import os
from pathlib import Path
import runpy
import secrets
from urllib.parse import urlencode


PORT = 8097
SERVICE = "resumes-service"
DATABASE = "database"


def internal(compose, path, payload=None, expected=200, *, authenticated=True):
    command = 'exec curl -sS --max-time 10 -w "\n%{http_code}"'
    if authenticated:
        command += ' -H "Authorization: Bearer ${ZHIPING_RESUMES_TOKEN:?}"'
    if payload is not None:
        command += ' -H "Content-Type: application/json" --data-binary "$2"'
    command += ' "$1"'
    raw = compose("exec", "-T", "server", "sh", "-ec", command, "resumes-check",
                  f"http://resumes:{PORT}/internal/resumes{path}", json.dumps(payload))
    body, _, status = raw.rpartition("\n")
    assert status == str(expected), f"internal resumes request returned {status}, expected {expected}"
    if expected == 200:
        return json.loads(body)


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    helpers = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    registered = runpy.run_path(str(tests / "principals-smoke.py"))["registered"]
    call, client, compose, upload = (helpers[name] for name in ("call", "client", "compose", "upload"))
    wait_for, publish, approve = (search[name] for name in ("wait_for", "publish", "approve"))

    def request(session, path, method="GET", payload=None, expected=200, *, raw=False):
        try:
            return call(session, path, method, payload, expected, raw=raw)
        except AssertionError as error:
            # The shared client includes the response body in status failures.
            details = error.args[0]
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None

    def login(username, role):
        session = client()
        account = request(session, "/session", "POST", {"username": username, "password": "demo-zhire"})["user"]
        assert account["id"] and account["role"] == role, "unexpected fixture account"
        return session, account

    def read(session, path):
        body, headers = request(session, path, raw=True)
        directives = {entry.strip().lower() for entry in headers.get("Cache-Control", "").split(",")}
        assert "no-store" in directives, f"missing no-store for {path.split('?')[0]}"
        return json.loads(body), headers.get("X-Resume-Source")

    def save(content, version):
        saved = request(owner, "/resume", "PUT", {"content": content, "version": version})
        assert (saved["content"], saved["version"]) == (content, version + 1), "incorrect resume save"
        return version + 1

    def upload_file(session, name, content):
        try:
            return {"id": upload(session, name, content), "name": name, "size": len(content)}
        except AssertionError:
            raise AssertionError("could not upload the synthetic fixture attachment") from None

    def apply(session, job_id, payload):
        result = request(session, f"/jobs/{job_id}/applications", "POST", payload)
        assert result["status"] == "SUBMITTED", "fixture application was not submitted"
        return result["id"]

    def check_online(session, path, content, version, source):
        result, actual_source = read(session, path)
        assert actual_source == source, "unexpected current resume source"
        assert (result["content"], result["version"]) == (content, version), "unexpected current resume"

    def check_files(session, path, included, excluded, source):
        workspace = request(session, path)
        assert workspace["resumeFilesSource"] == source, "unexpected workspace file source"
        files = workspace["files"]
        assert all(set(row) == {"id", "name", "size"} for row in files), "workspace exposes private file fields"
        assert included in files, "workspace is missing its owner's file"
        assert all(row["id"] != excluded["id"] for row in files), "workspace exposes another candidate's file"

    def check_company(session, company_id, query, snapshots, source):
        rows, actual_source = read(session, "/recruiter/applications" + query)
        assert actual_source == source, "unexpected recruiter applications source"
        assert all(row["company_id"] == company_id for row in rows), "recruiter read crossed company scope"
        by_id = {row["id"]: row for row in rows}
        for application_id, expected in snapshots.items():
            assert application_id in by_id, "recruiter read lost an application"
            row = by_id[application_id]
            actual = (row["resume_snapshot"], row["resume_version"], row["file_id"], row["file_name"])
            assert actual == expected, "recruiter application snapshot changed"

    def check_download(application_id, applicant, company, excluded_candidate, excluded_company, content):
        path = f"/applications/{application_id}/file"
        for session in (applicant, company):
            body, headers = request(session, path, raw=True)
            assert body == content, "application download did not preserve the submitted file"
            assert "no-store" in headers.get("Cache-Control", ""), "private download lacks no-store"
        request(guest, path, expected=401)
        request(excluded_candidate, path, expected=404)
        request(excluded_company, path, expected=404)

    def wait_for_service():
        wait_for("healthy resumes registration in Nacos", lambda: registered(compose, "resumes", PORT))
        wait_for("current resume using resumes service", lambda: read(owner, "/resume")[1] == SERVICE)

    def close_job(recruiter, job_id):
        result = request(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})
        assert result["ok"], "could not close the fixture job"

    guest = client()
    admin, _ = login("admin", "ADMIN")
    owner, owner_account = login("candidate", "CANDIDATE")
    other, other_account = login("demo.jiaqing", "CANDIDATE")
    recruiter, recruiter_account = login("qinghe.hr", "RECRUITER")
    other_recruiter, other_recruiter_account = login("xinghe.hr", "RECRUITER")
    owner_id, other_id = owner_account["id"], other_account["id"]
    company_id, other_company_id = recruiter_account["companyId"], other_recruiter_account["companyId"]
    assert owner_id != other_id and company_id != other_company_id, "fixture accounts must have separate scopes"
    wait_for_service()

    internal(compose, f"/{owner_id}", expected=401, authenticated=False)
    current = internal(compose, f"/{owner_id}")
    baseline, _ = read(owner, "/resume")
    assert (current["candidateId"], current["content"], current["version"]) == (
        owner_id, baseline["content"], baseline["version"]), "internal and gateway current resume differ"
    other_resume, _ = read(other, "/resume")

    marker = secrets.token_hex(6)
    original, edited, outage_edit = (f"虚构在线简历 {marker} 版本 {version}" for version in range(1, 4))
    original_version = save(original, baseline["version"])
    owner_file_content = "虚构候选人甲的附件".encode()
    other_file_content = "虚构候选人乙的附件".encode()
    owner_file = upload_file(owner, f"resume-owner-{marker}.txt", owner_file_content)
    other_file = upload_file(other, f"resume-other-{marker}.txt", other_file_content)

    with ExitStack() as fixtures:
        job_id = publish(recruiter, f"虚构简历验收岗位甲 {marker}")
        fixtures.callback(close_job, recruiter, job_id)
        other_job_id = publish(other_recruiter, f"虚构简历验收岗位乙 {marker}")
        fixtures.callback(close_job, other_recruiter, other_job_id)
        approve(admin, job_id)
        approve(admin, other_job_id)

        application_id = apply(owner, job_id, {"version": original_version})
        other_application_id = apply(other, other_job_id, {"file_id": other_file["id"]})
        online_snapshot = (original, original_version, None, None)
        other_snapshot = ("附件简历：" + other_file["name"], None, other_file["id"], other_file["name"])
        other_company_snapshots = {other_application_id: other_snapshot}
        owner_query = "?" + urlencode({"candidateId": other_id, "candidate_id": other_id})
        other_query = "?" + urlencode({"candidateId": owner_id, "candidate_id": owner_id})
        recruiter_query = "?" + urlencode({"companyId": other_company_id, "company_id": other_company_id,
                                           "applicationId": other_application_id, "application_id": other_application_id})
        other_recruiter_query = "?" + urlencode({"companyId": company_id, "company_id": company_id,
                                                 "applicationId": application_id, "application_id": application_id})

        def check_scope(source, content, version):
            request(guest, "/resume", expected=401)
            request(recruiter, "/resume" + owner_query, expected=403)
            request(guest, "/recruiter/applications", expected=401)
            request(owner, "/recruiter/applications" + recruiter_query, expected=403)
            assert "files" not in request(guest, "/workspace"), "guest workspace exposes private files"
            check_online(owner, "/resume" + owner_query, content, version, source)
            check_online(other, "/resume" + other_query, other_resume["content"], other_resume["version"], source)
            check_files(owner, "/workspace" + owner_query, owner_file, other_file, source)
            check_files(other, "/workspace" + other_query, other_file, owner_file, source)
            request(other, f"/files/{owner_file['id']}", expected=404)
            request(owner, f"/files/{other_file['id']}", expected=404)
            check_company(recruiter, company_id, recruiter_query, {application_id: online_snapshot}, source)
            check_company(other_recruiter, other_company_id, other_recruiter_query, other_company_snapshots, source)
            check_download(other_application_id, other, other_recruiter, owner, recruiter, other_file_content)

        snapshots_path = f"/companies/{company_id}/snapshots"
        other_snapshots_path = f"/companies/{other_company_id}/snapshots"
        ids = [application_id, other_application_id]
        internal(compose, snapshots_path, ids, expected=401, authenticated=False)
        internal(compose, snapshots_path, list(range(1, 102)), expected=400)
        assert internal(compose, snapshots_path, []) == [], "empty snapshot lookup returned records"
        assert internal(compose, snapshots_path, [other_application_id]) == [], "foreign snapshot returned"
        assert internal(compose, other_snapshots_path, [application_id]) == [], "foreign snapshot returned"

        def check_internal_snapshot(path, requested, company, application, job, applicant, expected):
            rows = internal(compose, path, requested)
            assert len(rows) == 1, "internal snapshot request crossed scope or lost a record"
            row = rows[0]
            assert (row["companyId"], row["applicationId"], row["jobId"], row["candidateId"]) == (
                company, application, job, applicant), "internal snapshot has incorrect scope"
            assert (row["content"], row["version"], row["fileId"], row["fileName"]) == expected, (
                "internal application snapshot changed")

        def check_internal_fixtures():
            check_internal_snapshot(snapshots_path, ids, company_id, application_id, job_id, owner_id, online_snapshot)
            check_internal_snapshot(other_snapshots_path, ids, other_company_id, other_application_id,
                                    other_job_id, other_id, other_snapshot)

        check_scope(SERVICE, original, original_version)
        edited_version = save(edited, original_version)
        check_scope(SERVICE, edited, edited_version)
        check_internal_fixtures()
        print("PASS resumes registration, internal authorization, company scope and immutable snapshots", flush=True)

        try:
            compose("stop", "-t", "10", "resumes")
            check_scope(DATABASE, edited, edited_version)
            outage_version = save(outage_edit, edited_version)
            request(owner, "/resume", "PUT", {"content": edited, "version": edited_version}, expected=409)
            request(owner, f"/jobs/{other_job_id}/applications", "POST", {"file_id": other_file["id"]}, expected=404)
            outage_application_id = apply(owner, other_job_id, {"file_id": owner_file["id"]})
            outage_snapshot = ("附件简历：" + owner_file["name"], None, owner_file["id"], owner_file["name"])
            other_company_snapshots[outage_application_id] = outage_snapshot
            check_scope(DATABASE, outage_edit, outage_version)
            check_download(outage_application_id, owner, other_recruiter, other, recruiter, owner_file_content)
            print("PASS resume database fallback, attachment isolation and writes during outage", flush=True)
        finally:
            compose("start", "resumes")

        wait_for_service()
        check_scope(SERVICE, outage_edit, outage_version)
        check_internal_fixtures()
        check_internal_snapshot(other_snapshots_path, [application_id, outage_application_id], other_company_id,
                                outage_application_id, other_job_id, owner_id, outage_snapshot)
        check_download(outage_application_id, owner, other_recruiter, other, recruiter, owner_file_content)
        print("PASS resume service recovery retains outage writes and original snapshots", flush=True)


if __name__ == "__main__":
    main()
