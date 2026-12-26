"""Exercise notification delivery and discovery on the disposable Linux Actions stack."""

import json
import os
from pathlib import Path
import runpy
import secrets
import subprocess
import time


REGISTRY = ("http://nacos:8848/nacos/v3/client/ns/instance/list"
            "?serviceName=zhiping-notifications&healthyOnly=true")
SERVICE = "notifications-service"
ANALYTICS = "analytics-service"
DATABASE = "database"


def registered(compose):
    try:
        raw = compose("exec", "-T", "server", "curl", "-fsS", "--max-time", "5", REGISTRY)
    except subprocess.CalledProcessError:
        return False
    response = json.loads(raw)
    return response.get("code") == 0 and any(
        instance.get("healthy") is True and instance.get("enabled") is True
        and instance.get("ip") and instance.get("port") == 8093
        for instance in (response.get("data") or [])
    )


def check_database_grants(compose):
    grants = compose(
        "exec", "-T", "db", "sh", "-ec",
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N -B -e "$1"',
        "notice-grants", "SHOW GRANTS FOR 'zhiping_notice'@'%'",
    )
    expected = {
        "zhiping.notices": {"SELECT", "INSERT", "UPDATE (is_read)"},
        "zhiping.notice_tasks": {"SELECT", "DELETE"},
    }
    observed = {}
    for grant in grants.splitlines():
        # Keep any account or authentication details out of assertion output.
        permissions, _, _ = grant.partition(" TO ")
        assert "WITH GRANT OPTION" not in grant, "notification account can delegate access"
        privileges, _, target = permissions.removeprefix("GRANT ").replace("`", "").partition(" ON ")
        if (privileges, target) == ("USAGE", "*.*"):
            continue
        assert target in expected, "unexpected notification account grant"
        observed.setdefault(target, set()).update(privilege.strip() for privilege in privileges.split(","))
    assert observed == expected, "unexpected privileges for notification tables"


def notices_with_text(workspace, text):
    return [notice for notice in workspace["notices"] if notice["content"] == text]


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    helpers = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    wait_for = runpy.run_path(str(tests / "tasks-smoke.py"))["wait_for"]
    call, compose, login, upload = (helpers[name] for name in ("call", "compose", "login", "upload"))

    candidate, recruiter, admin = (login(name) for name in ("candidate", "qinghe.hr", "admin"))

    def workspace(session):
        return call(session, "/workspace")

    wait_for("healthy notification registration in Nacos", lambda: registered(compose))
    wait_for("workspace using the notification service", lambda: workspace(candidate)["noticeSource"] == SERVICE)
    status = compose("exec", "-T", "server", "curl", "-sS", "--max-time", "10", "-o", "/dev/null",
                     "-w", "%{http_code}", "http://notifications:8093/internal/notices/1")
    assert status == "403", f"anonymous notification access returned {status}"
    check_database_grants(compose)
    print("PASS Nacos registration, independent notification reads and restricted database account", flush=True)

    title = "虚构通知验收岗位" + secrets.token_hex(4)
    job_id = search["publish"](recruiter, title, description="虚构的通知验收职位。")
    search["approve"](admin, job_id)
    file_id = upload(candidate, "notification-fixture.txt", "用于通知验收的虚构附件。".encode())
    approval_text = f"「{title}」已审核，详情可在职位管理中查看"
    approval, = wait_for("existing approval notification",
                         lambda: notices_with_text(workspace(recruiter), approval_text))
    candidate_text = f"你已成功投递「{title}」"
    recruiter_text = f"「{title}」收到一份新投递"

    try:
        compose("stop", "-t", "10", "notifications")
        applied = call(candidate, f"/jobs/{job_id}/applications", "POST", {"file_id": file_id})
        assert applied["id"] and applied["status"] == "SUBMITTED"
        candidate_fallback, recruiter_fallback = workspace(candidate), workspace(recruiter)
        assert candidate_fallback["noticeSource"] == recruiter_fallback["noticeSource"] == DATABASE
        historical, = notices_with_text(recruiter_fallback, approval_text)
        assert historical["id"] == approval["id"], "database fallback lost the approval notice"
        assert not notices_with_text(candidate_fallback, candidate_text)
        assert not notices_with_text(recruiter_fallback, recruiter_text)
    finally:
        compose("start", "notifications")

    def delivered_notices():
        candidate_workspace, recruiter_workspace = workspace(candidate), workspace(recruiter)
        if candidate_workspace["noticeSource"] != SERVICE or recruiter_workspace["noticeSource"] != SERVICE:
            return None
        candidate_notices = notices_with_text(candidate_workspace, candidate_text)
        recruiter_notices = notices_with_text(recruiter_workspace, recruiter_text)
        assert len(candidate_notices) <= 1 and len(recruiter_notices) <= 1, "duplicate application notice"
        if candidate_notices and recruiter_notices:
            return candidate_notices[0], recruiter_notices[0]

    wait_for("notification registration after service restart", lambda: registered(compose))
    candidate_notice, recruiter_notice = wait_for("delivery to candidate and recruiter", delivered_notices)
    assert not candidate_notice["read"] and not recruiter_notice["read"]
    assert call(candidate, "/actions/read", "POST", {"id": recruiter_notice["id"]})["ok"]
    candidate_notice, recruiter_notice = delivered_notices()
    assert not candidate_notice["read"] and not recruiter_notice["read"], "cross-account read changed a notice"
    assert call(candidate, "/actions/read", "POST", {"id": candidate_notice["id"]})["ok"]
    candidate_notice, recruiter_notice = delivered_notices()
    assert candidate_notice["read"] and not recruiter_notice["read"]
    print("PASS application during a notification outage, deferred delivery and account-scoped reads", flush=True)

    wait_for("admin workspace using analytics before Nacos stop", lambda: workspace(admin)["stats"]["source"] == ANALYTICS)
    try:
        compose("stop", "-t", "10", "nacos")
        # Wait beyond the server's ten-second discovery cache.
        time.sleep(16)
        fallback = workspace(candidate)
        assert fallback["noticeSource"] == DATABASE
        assert workspace(admin)["stats"]["source"] == DATABASE
        historical, = notices_with_text(fallback, candidate_text)
        assert historical["id"] == candidate_notice["id"] and historical["read"]
    finally:
        compose("start", "nacos")

    wait_for("notification registration after Nacos restart", lambda: registered(compose))
    candidate_notice, recruiter_notice = wait_for("notification reads after Nacos restart", delivered_notices)
    wait_for("admin workspace using analytics after Nacos restart", lambda: workspace(admin)["stats"]["source"] == ANALYTICS)
    assert candidate_notice["read"] and not recruiter_notice["read"]
    print("PASS registry outage fallback and recovery for notifications and analytics", flush=True)


if __name__ == "__main__":
    main()
