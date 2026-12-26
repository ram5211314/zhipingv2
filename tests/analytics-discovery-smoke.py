"""Exercise analytics discovery and database fallback on the disposable Linux Actions stack."""

from datetime import date, timedelta
import json
import os
from pathlib import Path
import runpy
import secrets
import subprocess
from urllib.parse import urlencode


REGISTRY = ("http://nacos:8848/nacos/v3/client/ns/instance/list"
            "?serviceName=zhiping-analytics&healthyOnly=true")
SERVICE = "analytics-service"
DATABASE = "database"
ADMIN_METRICS = ("users", "companies", "jobs", "applications")
RECRUITER_METRICS = {"openJobs", "newApplications", "pendingApplications", "todayInterviews"}


def registered(compose):
    try:
        raw = compose("exec", "-T", "server", "curl", "-fsS", "--max-time", "5", REGISTRY)
    except subprocess.CalledProcessError:
        return False
    response = json.loads(raw)
    return response.get("code") == 0 and any(
        instance.get("healthy") is True and instance.get("enabled") is True
        and instance.get("ip") and instance.get("port") == 8092
        for instance in (response.get("data") or [])
    )


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")

    tests = Path(__file__).parent
    helpers = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    wait_for = runpy.run_path(str(tests / "tasks-smoke.py"))["wait_for"]
    call, compose, login = (helpers[name] for name in ("call", "compose", "login"))

    candidate, qinghe, xinghe, admin = (login(name) for name in ("candidate", "qinghe.hr", "xinghe.hr", "admin"))
    qinghe_id = call(qinghe, "/session")["user"]["companyId"]
    xinghe_id = call(xinghe, "/session")["user"]["companyId"]
    assert qinghe_id and xinghe_id and qinghe_id != xinghe_id

    def workspace(session, **params):
        path = "/workspace"
        if params:
            path += "?" + urlencode(params)
        return call(session, path)

    def admin_stats(**params):
        result = workspace(admin, **params)
        assert "recruiterStats" not in result
        return result["stats"]

    def recruiter_stats(session, **params):
        result = workspace(session, **params)
        assert "stats" not in result
        stats = result["recruiterStats"]
        assert stats.keys() == RECRUITER_METRICS | {"day", "source"}, stats
        assert all(type(stats[key]) is int and stats[key] >= 0 for key in RECRUITER_METRICS), stats
        return stats

    wait_for("healthy analytics registration in Nacos", lambda: registered(compose))
    wait_for("admin workspace using analytics", lambda: admin_stats()["source"] == SERVICE)
    status = compose("exec", "-T", "server", "curl", "-sS", "--max-time", "10", "-o", "/dev/null",
                     "-w", "%{http_code}", "http://analytics:8092/internal/analytics/recruiter?companyId=1&day=2026-12-23")
    assert status == "401", f"anonymous analytics access returned {status}"
    print("PASS analytics discovery and authentication of the internal recruiter endpoint", flush=True)

    qinghe_before, xinghe_before = recruiter_stats(qinghe), recruiter_stats(xinghe)
    assert qinghe_before["source"] == xinghe_before["source"] == SERVICE
    day = date.fromisoformat(qinghe_before["day"])
    days = [(day + timedelta(days=offset)).isoformat() for offset in (-1, 0, 1)]
    date_filter = {"from": days[0], "to": days[-1]}
    admin_before = admin_stats(**date_filter)
    assert admin_before["source"] == SERVICE

    title = "虚构统计验收岗位" + secrets.token_hex(4)
    job_id = search["publish"](qinghe, title, description="用于统计验收的虚构职位。")
    search["approve"](admin, job_id)
    applied = call(candidate, f"/jobs/{job_id}/applications", "POST", {})
    assert applied["id"] and applied["status"] == "SUBMITTED"

    qinghe_after = qinghe_before | {
        key: qinghe_before[key] + 1 for key in ("openJobs", "newApplications", "pendingApplications")
    }
    assert recruiter_stats(qinghe, companyId=xinghe_id) == qinghe_after
    assert recruiter_stats(xinghe, companyId=qinghe_id) == xinghe_before
    assert {"stats", "recruiterStats"}.isdisjoint(workspace(candidate, companyId=qinghe_id, **date_filter))

    admin_after, admin_all_time = admin_stats(**date_filter), admin_stats()
    assert admin_after["source"] == admin_all_time["source"] == SERVICE
    assert [bucket["date"] for bucket in admin_after["trend"]] == days
    for metric in ADMIN_METRICS:
        increase = int(metric in ("jobs", "applications"))
        assert admin_after[metric] == admin_before[metric] + increase, metric
        assert admin_after[metric] == sum(bucket[metric] for bucket in admin_after["trend"]), metric
    print("PASS recruiter statistics scoped to the session company and dated admin totals", flush=True)

    wait_for("workspace using notifications before analytics stop",
             lambda: workspace(candidate)["noticeSource"] == "notifications-service")
    try:
        compose("stop", "-t", "10", "analytics")
        assert admin_stats(**date_filter) == (admin_after | {"source": DATABASE})
        assert admin_stats() == (admin_all_time | {"source": DATABASE})
        assert recruiter_stats(qinghe, companyId=xinghe_id) == (qinghe_after | {"source": DATABASE})
        assert recruiter_stats(xinghe, companyId=qinghe_id) == (xinghe_before | {"source": DATABASE})
        candidate_fallback = workspace(candidate, companyId=qinghe_id, **date_filter)
        assert candidate_fallback["noticeSource"] == "notifications-service"
        assert {"stats", "recruiterStats"}.isdisjoint(candidate_fallback)
    finally:
        compose("start", "analytics")

    wait_for("analytics registration after service restart", lambda: registered(compose))
    wait_for("admin workspace using analytics after restart", lambda: admin_stats(**date_filter)["source"] == SERVICE)
    assert admin_stats(**date_filter) == admin_after
    assert admin_stats() == admin_all_time
    assert recruiter_stats(qinghe) == qinghe_after and recruiter_stats(xinghe) == xinghe_before
    assert call(qinghe, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})["ok"]
    print("PASS analytics outage fallback preserving dated totals, trends and notification service, then recovery", flush=True)


if __name__ == "__main__":
    main()
