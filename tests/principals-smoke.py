"""Check directory discovery and session revocation on the disposable Linux Actions stack."""

import json
import os
from pathlib import Path
import runpy
import subprocess
from urllib.parse import urlencode


REGISTRY = "http://nacos:8848/nacos/v3/client/ns/instance/list"
USERS = "users-service"
COMPANIES = "companies-service"
DATABASE = "database"
FIXTURE_REASON = "虚构目录验收意见"


def registered(compose, service, port):
    query = urlencode({"serviceName": f"zhiping-{service}", "healthyOnly": "true"})
    try:
        raw = compose("exec", "-T", "server", "curl", "-fsS", "--max-time", "5", f"{REGISTRY}?{query}")
    except subprocess.CalledProcessError:
        return False
    response = json.loads(raw)
    return response.get("code") == 0 and any(
        instance.get("healthy") is True and instance.get("enabled") is True
        and instance.get("ip") and instance.get("port") == port
        for instance in (response.get("data") or [])
    )


def check_internal_access(compose, service, port, path):
    url = f"http://{service}:{port}{path}"
    status_only = 'curl -sS --max-time 10 -o /dev/null -w "%{http_code}"'
    token = f"ZHIPING_{service.upper()}_TOKEN"
    prefix = ("exec", "-T", "server", "sh", "-ec")
    anonymous = compose(*prefix, f'exec {status_only} "$1"', "directory-check", url)
    assert anonymous == "401", f"anonymous {service} access returned {anonymous}"
    # Expand the token inside the container and print only the HTTP status.
    authorized = compose(*prefix, f'exec {status_only} -H "Authorization: Bearer ${{{token}:?}}" "$1"',
                         "directory-check", url)
    assert authorized == "200", f"authorized {service} access returned {authorized}"


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    helpers = runpy.run_path(str(tests / "attachments-smoke.py"))
    wait_for = runpy.run_path(str(tests / "tasks-smoke.py"))["wait_for"]
    call, client, compose = (helpers[name] for name in ("call", "client", "compose"))

    def request(session, path, method="GET", payload=None, expected=200):
        try:
            return call(session, path, method, payload, expected)
        except AssertionError as error:
            details = error.args[0]
            # The shared client includes the response body in status errors.
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None

    def login(username, expected=200):
        session = client()
        response = request(session, "/session", "POST", {"username": username, "password": "demo-zhire"}, expected)
        if expected == 200:
            assert response["user"]["id"], "login returned no account ID"
        return session

    def wait_for_registration(service, port):
        wait_for(f"healthy {service} registration in Nacos", lambda: registered(compose, service, port))

    for service, port, path in (("users", 8094, "/internal/users/1"),
                                ("companies", 8095, "/internal/companies")):
        wait_for_registration(service, port)
        check_internal_access(compose, service, port, path)
    print("PASS healthy directory registrations and bearer-protected internal endpoints", flush=True)

    guest = client()
    admin = login("admin")
    recruiter = login("qinghe.hr")
    company_id = request(recruiter, "/session")["user"]["companyId"]
    other_company_id = request(login("xinghe.hr"), "/session")["user"]["companyId"]
    assert company_id and other_company_id and company_id != other_company_id, "invalid recruiter fixtures"

    def managed_companies():
        return {row["id"]: row for row in request(admin, "/workspace")["companies"]}

    original_companies = managed_companies()
    original_company = original_companies[company_id]
    active_company_ids = {row["id"] for row in original_companies.values() if row["status"] == "ACTIVE"}
    assert {company_id, other_company_id} <= active_company_ids, "recruiter fixtures must be active"
    assert original_companies.keys() - active_company_ids, "expected a non-active company fixture"

    def check_public_companies(session, expected_ids, company_source):
        workspace = request(session, "/workspace")
        assert workspace["companySource"] == company_source, "unexpected public company source"
        rows = workspace["companies"]
        assert {row["id"] for row in rows} == expected_ids, "public company visibility differs from active records"
        assert all(row["status"] == "ACTIVE" for row in rows), "public companies include an inactive record"
        assert all(row.get("reason", "") == "" for row in rows), "public companies expose a certification opinion"

    def change_status(resource, resource_id, status, reason):
        result = request(admin, f"/actions/{resource}Status", "POST",
                         {"id": resource_id, "status": status, "reason": reason})
        assert result["ok"], f"could not set {resource} status to {status}"

    def check_user_revocation(identity_source):
        candidate, unused = (login("candidate") for _ in range(2))
        candidate_id = request(candidate, "/session")["user"]["id"]
        assert request(unused, "/session")["user"]["id"] == candidate_id
        assert request(candidate, "/workspace")["identitySource"] == identity_source
        try:
            change_status("user", candidate_id, "DISABLED", FIXTURE_REASON)
            request(candidate, "/session", expected=401)
            login("candidate", expected=401)
        finally:
            change_status("user", candidate_id, "ACTIVE", "")

        request(unused, "/session", expected=401)
        request(candidate, "/session", expected=401)
        fresh = login("candidate")
        assert request(fresh, "/session")["user"]["id"] == candidate_id

    def check_company_revocation(current, company_source):
        unused = login("qinghe.hr")
        request(unused, "/recruiter/jobs")
        try:
            change_status("company", company_id, "ACTIVE", FIXTURE_REASON)
            assert managed_companies()[company_id]["reason"] == FIXTURE_REASON, "missing certification fixture"
            check_public_companies(guest, active_company_ids, company_source)
            check_public_companies(current, active_company_ids, company_source)

            change_status("company", company_id, "DISABLED", FIXTURE_REASON)
            request(current, "/recruiter/jobs", expected=403)
            login("qinghe.hr", expected=403)
            check_public_companies(guest, active_company_ids - {company_id}, company_source)
        finally:
            change_status("company", company_id, original_company["status"], original_company["reason"])

        request(unused, "/recruiter/jobs", expected=401)
        request(current, "/recruiter/jobs", expected=401)
        fresh = login("qinghe.hr")
        assert request(fresh, "/session")["user"]["companyId"] == company_id
        assert request(fresh, "/recruiter/jobs"), "fresh session cannot access the restored company jobs"
        check_public_companies(guest, active_company_ids, company_source)
        return fresh

    def check_sources_and_scope(current, identity_source, company_source):
        def read_sources():
            workspace = request(current, "/workspace")
            if (workspace["identitySource"], workspace["companySource"]) == (identity_source, company_source):
                return workspace

        original = wait_for(f"workspace using {identity_source} for identity and {company_source} for companies",
                            read_sources)
        spoofed_query = "?" + urlencode({"companyId": other_company_id})
        tampered = request(current, "/workspace" + spoofed_query)
        for key in ("identitySource", "companySource", "recruiterStats", "approvals", "interviews", "messages", "notes"):
            assert tampered[key] == original[key], f"companyId changed recruiter workspace field {key}"
        jobs = request(current, "/recruiter/jobs" + spoofed_query)
        assert jobs and {job["company_id"] for job in jobs} == {company_id}, "companyId bypassed recruiter job scope"
        check_public_companies(guest, active_company_ids, company_source)

    check_sources_and_scope(recruiter, USERS, COMPANIES)
    check_user_revocation(USERS)
    recruiter = check_company_revocation(recruiter, COMPANIES)
    print("PASS active-only public companies, recruiter company scope and session revocation with services online", flush=True)

    try:
        compose("stop", "-t", "10", "users")
        check_sources_and_scope(recruiter, DATABASE, COMPANIES)
        check_user_revocation(DATABASE)
    finally:
        compose("start", "users")

    wait_for_registration("users", 8094)
    check_sources_and_scope(recruiter, USERS, COMPANIES)
    print("PASS independent identity fallback, account revocation during outage and user service recovery", flush=True)

    try:
        compose("stop", "-t", "10", "companies")
        check_sources_and_scope(recruiter, USERS, DATABASE)
        recruiter = check_company_revocation(recruiter, DATABASE)
    finally:
        compose("start", "companies")

    wait_for_registration("companies", 8095)
    check_sources_and_scope(recruiter, USERS, COMPANIES)
    print("PASS independent company fallback, company revocation during outage and company service recovery", flush=True)


if __name__ == "__main__":
    main()
