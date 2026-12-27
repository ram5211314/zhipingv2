"""Check fair permissions, registration and recovery on the disposable Linux Actions stack."""

from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
import json
import os
from pathlib import Path
import runpy
import secrets
from threading import Barrier
from urllib.parse import urlencode


PORT = 8099
SERVICE = "fairs-service"
DATABASE = "database"
FAIR = "/actions/fair"
JOIN = "/actions/join"
PUBLIC_STATUSES = {"OPEN", "LIVE"}
EVENT_TIME = "2035-05-17T09:30:00"


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    attachments = runpy.run_path(str(tests / "attachments-smoke.py"))
    directory = runpy.run_path(str(tests / "principals-smoke.py"))
    call, client, compose = (attachments[name] for name in ("call", "client", "compose"))
    registered, check_internal_access = (directory[name] for name in ("registered", "check_internal_access"))
    wait_for = runpy.run_path(str(tests / "search-smoke.py"))["wait_for"]

    def request(session, path, method="GET", payload=None, expected=200, *, raw=False):
        try:
            return call(session, path, method, payload, expected, raw=raw)
        except AssertionError as error:
            # Status failures in the shared helper include a response body.
            details = error.args[0]
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None

    def login(username, role):
        session = client()
        account = request(session, "/session", "POST", {"username": username, "password": "demo-zhire"})["user"]
        assert account["id"] and account["role"] == role, "unexpected fixture account"
        return session, account

    def internal_rows():
        raw = compose(
            "exec", "-T", "server", "sh", "-ec",
            'exec curl -fsS --max-time 10 -H "Authorization: Bearer ${ZHIPING_FAIRS_TOKEN:?}" "$1"',
            "fairs-check", f"http://fairs:{PORT}/internal/fairs",
        )
        rows = json.loads(raw)
        assert isinstance(rows, list), "expected a JSON array of internal fairs"
        assert all(row["status"] in PUBLIC_STATUSES and row.get("attendees") is None
                   and row.get("joinedBy") is None for row in rows), "public internal fairs exposed private data"
        return rows

    def public_rows(rows):
        assert isinstance(rows, list), "expected a JSON array of fairs"
        assert all(row["status"] in PUBLIC_STATUSES and "attendees" not in row for row in rows), (
            "public fairs exposed a private status or attendee list")
        return rows

    def workspace(session, source, *, manage=False, query=""):
        response = request(session, "/workspace" + query)
        assert response["fairSource"] == source, "unexpected workspace fair source"
        rows = response["fairs"]
        if manage:
            assert "fairs" in response["permissions"], "fixture manager is missing fair permission"
            assert all(isinstance(row["attendees"], list) for row in rows), "manager cannot read attendee lists"
            return rows
        return public_rows(rows)

    def mutate(session, path, payload, source):
        body, headers = request(session, path, "POST", payload, raw=True)
        result = json.loads(body)
        assert result == {"ok": True, "id": result["id"]} and result["id"] > 0, "invalid fair action response"
        assert headers.get("X-Fair-Source") == source, f"unexpected routing for {path}"
        return result["id"]

    def update(fair_id, status, source, **fields):
        assert mutate(admin, FAIR, {"id": fair_id, "status": status, **fields}, source) == fair_id, (
            "fair update changed the ID")

    def join(session, fair_id, source):
        assert mutate(session, JOIN, {"id": fair_id}, source) == fair_id, "registration returned the wrong fair ID"

    def fair_row(rows, fair_id, visible=True):
        matches = [row for row in rows if row["id"] == fair_id]
        assert len(matches) == int(visible), "fair visibility or multiplicity is incorrect"
        return matches[0] if visible else None

    def wait_for_service():
        wait_for("healthy fairs registration in Nacos", lambda: registered(compose, "fairs", PORT))
        wait_for("workspace using the fairs service", lambda: request(guest, "/workspace")["fairSource"] == SERVICE)

    guest = client()
    wait_for_service()
    check_internal_access(compose, "fairs", PORT, "/internal/fairs")
    initial_public = workspace(guest, SERVICE)
    assert initial_public and {row["id"] for row in internal_rows()} == {row["id"] for row in initial_public}, (
        "internal and anonymous public fair lists differ")

    admin, _ = login("admin", "ADMIN")
    owner, owner_account = login("candidate", "CANDIDATE")
    retry, retry_account = login("candidate", "CANDIDATE")
    other, other_account = login("demo.jiaqing", "CANDIDATE")
    recruiter, recruiter_account = login("qinghe.hr", "RECRUITER")
    owner_id, other_id = owner_account["id"], other_account["id"]
    assert owner_id == retry_account["id"] and owner_id != other_id, "invalid candidate fixtures"
    company_id = recruiter_account["companyId"]
    companies = {row["id"]: row for row in request(admin, "/workspace")["companies"]}
    assert companies[company_id]["status"] == "ACTIVE", "expected an active fixture company"
    inactive_id = next(row["id"] for row in companies.values() if row["status"] != "ACTIVE")

    marker = "zhifairsmoke" + secrets.token_hex(6)
    first_title, second_title = f"{marker} primary", f"{marker} outage"
    place, changed_place = "虚构会场甲", "虚构会场乙"
    fixture_titles = {first_title, second_title}
    spoofed = "?" + urlencode({"manage": "true", "candidate_id": owner_id, "candidateId": owner_id})

    def create(title, source):
        return mutate(admin, FAIR, {"title": title, "place": place, "time": EVENT_TIME,
                                    "status": "DRAFT", "company_ids": [inactive_id, company_id]}, source)

    def check_fair(fair_id, source, status, title, expected_place, attendee_ids=()):
        def check_details(row, expected_companies, company_key="company_ids"):
            assert (row["status"], row["title"], row["place"]) == (status, title, expected_place), "incorrect fair details"
            assert datetime.fromisoformat(row["time"]) == datetime.fromisoformat(EVENT_TIME), "incorrect event time"
            assert set(row[company_key]) == expected_companies, "incorrect fair company visibility"
            assert row["count"] == len(attendee_ids), "incorrect count after fair registrations"

        managed = fair_row(workspace(admin, source, manage=True), fair_id)
        check_details(managed, {company_id, inactive_id})
        attendees = managed["attendees"]
        assert {row["id"] for row in attendees} == set(attendee_ids) and len(attendees) == len(attendee_ids), (
            "attendee list lost or duplicated a candidate")
        assert all(row["name"] and row["username"] and row["joined_at"] for row in attendees), "incomplete attendee list"
        visible = status in PUBLIC_STATUSES
        for session, candidate_id in ((guest, None), (owner, owner_id), (other, other_id),
                                      (recruiter, None), (restricted, None)):
            row = fair_row(workspace(session, source, query=spoofed), fair_id, visible)
            if visible:
                check_details(row, {company_id})
                assert row["joined"] is (candidate_id in attendee_ids), "joined crossed account scope"
        if source == SERVICE:
            row = fair_row(internal_rows(), fair_id, visible)
            if visible:
                check_details(row, {company_id}, "companies")

    def reject_write(session, path, payload, expected):
        request(session, path, "POST", payload, expected=expected)

    def seed_restricted_admin():
        # There is no public administrator creation endpoint. Copy only the demo password hash.
        sql = f"""
            INSERT INTO accounts (username, password_hash, display_name, role, permissions)
            SELECT '{marker}', password_hash, 'Fair Smoke Admin', 'ADMIN', '["users"]'
            FROM accounts WHERE username = 'admin';
            SELECT LAST_INSERT_ID();
        """
        return int(compose(
            "exec", "-T", "db", "sh", "-ec",
            'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE" -e "$1"',
            "fairs-fixtures", sql,
        ))

    def close_fixtures():
        rows = request(admin, "/workspace")["fairs"]
        fixture_ids = {row["id"] for row in rows if row["title"] in fixture_titles}
        for row in rows:
            if row["id"] not in fixture_ids or row["status"] == "CLOSED":
                continue
            if row["status"] == "DRAFT":
                request(admin, FAIR, "POST", {"id": row["id"], "status": "OPEN"})
            request(admin, FAIR, "POST", {"id": row["id"], "status": "CLOSED"})
        remaining = request(guest, "/workspace")["fairs"]
        assert not any(row["id"] in fixture_ids for row in remaining), "a fixture fair is still public"

    restricted_id = seed_restricted_admin()
    assert restricted_id > 0, "failed to create the restricted fixture account"
    try:
        restricted, restricted_account = login(marker, "ADMIN")
        assert restricted_account["id"] == restricted_id, "incorrect restricted fixture account"
        permission_list = request(restricted, "/workspace")["permissions"]
        assert permission_list == ["users"], "fixture must have a platform permission other than fairs"
        first = create(first_title, SERVICE)
        check_fair(first, SERVICE, "DRAFT", first_title, place)
        for session, status in ((guest, 401), (owner, 403), (recruiter, 403), (restricted, 403)):
            reject_write(session, FAIR, {"id": first, "status": "OPEN"}, status)
        reject_write(guest, JOIN, {"id": first}, 401)
        for session in (recruiter, admin, restricted):
            reject_write(session, JOIN, {"id": first}, 403)
        reject_write(owner, JOIN, {"id": first}, 409)
        reject_write(admin, FAIR, {"id": first, "status": "LIVE"}, 409)
        print("PASS fairs registration, internal authorization, draft visibility and gateway permissions", flush=True)

        update(first, "OPEN", SERVICE)
        starting_line = Barrier(2)

        def concurrent_join(session):
            starting_line.wait(timeout=10)
            join(session, first, SERVICE)

        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(concurrent_join, (owner, retry)))
        join(owner, first, SERVICE)
        check_fair(first, SERVICE, "OPEN", first_title, place, (owner_id,))
        update(first, "LIVE", SERVICE)
        check_fair(first, SERVICE, "LIVE", first_title, place, (owner_id,))
        reject_write(admin, FAIR, {"id": first, "status": "OPEN"}, 409)
        for session in (owner, other):
            reject_write(session, JOIN, {"id": first}, 409)
        print("PASS public company filtering, concurrent registration and per-account joined status", flush=True)

        try:
            compose("stop", "-t", "10", "fairs")
            assert request(guest, "/workspace")["companySource"] == "companies-service", (
                "fairs outage changed the company source")
            check_fair(first, DATABASE, "LIVE", first_title, place, (owner_id,))
            for session in (owner, other):
                reject_write(session, JOIN, {"id": first}, 409)
            update(first, "CLOSED", DATABASE, place=changed_place)
            check_fair(first, DATABASE, "CLOSED", first_title, changed_place, (owner_id,))
            reject_write(owner, JOIN, {"id": first}, 409)
            reject_write(admin, FAIR, {"id": first, "status": "OPEN"}, 409)

            second = create(second_title, DATABASE)
            check_fair(second, DATABASE, "DRAFT", second_title, place)
            reject_write(restricted, FAIR, {"id": second, "status": "OPEN"}, 403)
            update(second, "OPEN", DATABASE)
            join(other, second, DATABASE)
            join(other, second, DATABASE)
            check_fair(second, DATABASE, "OPEN", second_title, place, (other_id,))
            print("PASS fairs-only database fallback supports management and registration", flush=True)
        finally:
            compose("start", "fairs")

        wait_for_service()
        check_fair(first, SERVICE, "CLOSED", first_title, changed_place, (owner_id,))
        reject_write(admin, FAIR, {"id": first, "status": "LIVE"}, 409)
        reject_write(owner, JOIN, {"id": first}, 409)
        check_fair(second, SERVICE, "OPEN", second_title, place, (other_id,))
        join(other, second, SERVICE)
        check_fair(second, SERVICE, "OPEN", second_title, place, (other_id,))
        update(second, "CLOSED", SERVICE)
        reject_write(other, JOIN, {"id": second}, 409)
        reject_write(admin, FAIR, {"id": second, "status": "OPEN"}, 409)
        check_fair(second, SERVICE, "CLOSED", second_title, place, (other_id,))
        print("PASS fairs service recovery preserved management and registration changes", flush=True)
    finally:
        try:
            close_fixtures()
        finally:
            result = request(admin, "/actions/userStatus", "POST", {"id": restricted_id, "status": "DISABLED"})
            assert result == {"ok": True, "id": restricted_id}, "could not disable the restricted fixture account"


if __name__ == "__main__":
    main()
