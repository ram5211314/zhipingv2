"""Check public job discovery and fallback on the disposable Linux Actions stack."""

import json
import os
from pathlib import Path
import runpy
import secrets
from urllib.parse import urlencode


JOBS_PORT = 8096
SERVICE = "jobs-service"
DATABASE = "database"
ELASTICSEARCH = "elasticsearch"
PRIVATE_FIELDS = {"review_note", "approval_id"}


def internal_query(compose, payload, expected=200, *, authenticated=True):
    command = 'exec curl -sS --max-time 10 -w "\n%{http_code}" -H "Content-Type: application/json"'
    if authenticated:
        command += ' -H "Authorization: Bearer ${ZHIPING_JOBS_TOKEN:?}"'
    command += ' --data-binary "$2" "$1"'
    raw = compose("exec", "-T", "server", "sh", "-ec", command, "jobs-check",
                  f"http://jobs:{JOBS_PORT}/internal/jobs/query", json.dumps(payload))
    body, _, status = raw.rpartition("\n")
    assert status == str(expected), f"internal jobs request returned {status}, expected {expected}"
    if expected == 200:
        return json.loads(body)


def public_ids(rows):
    assert isinstance(rows, list), "expected a JSON array of public jobs"
    assert all(PRIVATE_FIELDS.isdisjoint(row) for row in rows), "public jobs expose internal fields"
    assert all(row["status"] == "OPEN" for row in rows), "public jobs include a non-open record"
    return [row["id"] for row in rows]


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    helpers = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    registered = runpy.run_path(str(tests / "principals-smoke.py"))["registered"]
    call, client, compose = (helpers[name] for name in ("call", "client", "compose"))
    wait_for, login, publish, approve, document, index_name, es = (
        search[name] for name in ("wait_for", "login", "publish", "approve", "document", "index_name", "es")
    )

    guest = client()

    def public(path, expected=200):
        body, headers = call(guest, path, expected=expected, raw=True)
        return (json.loads(body) if body else None), headers.get("X-Job-Source")

    def wait_for_service():
        wait_for("healthy jobs registration in Nacos", lambda: registered(compose, "jobs", JOBS_PORT))
        wait_for("public list using jobs service", lambda: public("/jobs")[1] == SERVICE)

    wait_for_service()
    internal_query(compose, {}, expected=401, authenticated=False)
    internal_ids = public_ids(internal_query(compose, {}))
    listed, source = public("/jobs")
    assert source == SERVICE
    assert internal_ids and sorted(internal_ids) == sorted(public_ids(listed)), "internal and public job lists differ"
    assert internal_query(compose, {"ids": []}) == [], "an empty ID filter returned jobs"
    first_id = internal_ids[0]
    assert public_ids(internal_query(compose, {"ids": [first_id]})) == [first_id], "incorrect internal ID filter"
    internal_query(compose, {"ids": list(range(first_id, first_id + 201))}, expected=400)
    print("PASS jobs registration, internal authorization and query bounds", flush=True)

    admin, _ = login("admin", "ADMIN")
    recruiter, company_id = login("qinghe.hr", "RECRUITER")
    company = next(row for row in call(admin, "/workspace")["companies"] if row["id"] == company_id)
    assert company["status"] == "ACTIVE", "jobs fixture company must be active"
    marker = "zhijobsmoke" + secrets.token_hex(6)
    title = f"{marker} 测试职位"
    query = "?" + urlencode({"q": marker, "company_id": company_id})
    list_path = "/jobs" + query
    search_path = "/jobs/search" + query
    wait_for("initial Elasticsearch search", lambda: search["search"](guest, marker) == (ELASTICSEARCH, []))

    job_id = publish(recruiter, title)
    detail_path = f"/jobs/{job_id}"

    def check_visibility(visible, expected_source):
        expected_ids = [job_id] if visible else []
        listed, list_source = public(list_path)
        assert list_source == expected_source, (list_path, list_source, expected_source)
        assert public_ids(listed) == expected_ids, "unexpected public job list"

        if visible:
            detail, detail_source = public(detail_path)
            assert detail_source == expected_source, (detail_path, detail_source, expected_source)
            assert public_ids([detail]) == expected_ids, "unexpected public job detail"
            assert detail["title"] == title and detail["company_id"] == company_id, "incorrect job detail"
        else:
            call(guest, detail_path, expected=404)

        result, search_source = public(search_path)
        assert result["source"] == ELASTICSEARCH, "Elasticsearch should remain available"
        assert public_ids(result["items"]) == expected_ids, "unexpected public job search results"
        if visible:
            assert search_source == expected_source, (search_path, search_source, expected_source)

    def set_company(status, reason):
        result = call(admin, "/actions/companyStatus", "POST", {"id": company_id, "status": status, "reason": reason})
        assert result["ok"], f"could not set fixture company status to {status}"

    try:
        check_visibility(False, SERVICE)
        approve(admin, job_id)
        wait_for("approved job indexed", lambda: document(job_id))
        check_visibility(True, SERVICE)
        print("PASS public list, detail and indexed search respect job approval", flush=True)

        try:
            compose("stop", "-t", "10", "jobs")
            check_visibility(True, DATABASE)
            workspace = call(recruiter, "/workspace")
            assert workspace["identitySource"] == "users-service", "identity service should remain available"
            assert workspace["companySource"] == "companies-service", "company service should remain available"

            # Keep the previously searchable document in place while the company is disabled.
            settings = f"/{index_name()}/_settings"
            try:
                es(settings, "PUT", {"index.blocks.write": True})
                try:
                    set_company("DISABLED", "虚构职位服务验收")
                    check_visibility(False, DATABASE)
                    assert document(job_id), "expected the disabled company's document to remain indexed"
                finally:
                    set_company(company["status"], company["reason"])
            finally:
                es(settings, "PUT", {"index.blocks.write": False})
        finally:
            compose("start", "jobs")

        wait_for_service()
        wait_for("restored company job searchable",
                 lambda: search["search"](guest, marker, company_id=company_id) == (ELASTICSEARCH, [job_id]))
        check_visibility(True, SERVICE)
        print("PASS jobs-only fallback, stale index filtering and service recovery", flush=True)
    finally:
        # Disabling the company revokes the original recruiter session.
        recruiter, _ = login("qinghe.hr", "RECRUITER")
        result = call(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})
        assert result["ok"], "could not close the fixture job"

    check_visibility(False, SERVICE)
    wait_for("closed job removed from Elasticsearch", lambda: document(job_id) is None)
    print("PASS closed job hidden from the public list, detail and search", flush=True)


if __name__ == "__main__":
    main()
