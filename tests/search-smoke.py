"""Exercise job search on a disposable Linux Compose stack."""

import argparse
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import subprocess
import time
from urllib.parse import urlencode
from urllib.request import HTTPCookieProcessor, Request, build_opener


ROOT = Path(__file__).resolve().parents[1]
ALIAS = "/zhiping-public-jobs"


def client():
    return build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))


def api(session, path, payload=None, method=None):
    base = "http://127.0.0.1:" + os.getenv("WEB_PORT", "8090")
    request = Request(
        base + "/api" + path,
        method=method,
        headers={"X-Zhiping-Request": "web", "Content-Type": "application/json"},
        data=None if payload is None else json.dumps(payload).encode(),
    )
    with session.open(request, timeout=15) as response:
        assert response.headers.get("X-Request-Id"), "expected the gateway request ID"
        return json.load(response)


def compose(*arguments, capture=False):
    return subprocess.run(
        ["docker", "compose", *arguments],
        cwd=ROOT,
        check=True,
        capture_output=capture,
        encoding="utf-8",
        timeout=40,
    ).stdout


def es(path, method="GET", payload=None, expected=(200,)):
    command = [
        "exec", "-T", "search", "curl", "-sS", "--max-time", "10",
        "-w", "\n%{http_code}", "-X", method, "http://127.0.0.1:9200" + path,
    ]
    if payload is not None:
        command += ["-H", "Content-Type: application/json", "--data-binary", json.dumps(payload)]
    body, _, status = compose(*command, capture=True).rpartition("\n")
    assert int(status) in expected, (method, path, status, body)
    return json.loads(body)


def document(job_id):
    hit = es(f"{ALIAS}/_doc/{job_id}?realtime=false", expected=(200, 404))
    if hit.get("found"):
        assert hit["_source"]["id"] == job_id, hit
        return hit["_source"]
    return None


def index_name():
    aliases = es("/_alias" + ALIAS)
    assert len(aliases) == 1, aliases
    return next(iter(aliases))


def wait_for(label, check, timeout=150):
    deadline = time.monotonic() + timeout
    while True:
        result = check()
        if result:
            return result
        if time.monotonic() >= deadline:
            raise AssertionError(f"Timed out waiting for {label}")
        time.sleep(1)


def search(guest, query, **filters):
    result = api(guest, "/jobs/search?" + urlencode({"q": query, **filters}))
    return result["source"], [job["id"] for job in result["items"]]


def check_search(guest, query, source, ids, **filters):
    actual = search(guest, query, **filters)
    assert actual == (source, ids), (query, filters, (source, ids), actual)


def login(username, role):
    session = client()
    user = api(session, "/session", {"username": username, "password": "demo-zhire"})["user"]
    assert user["role"] == role, (username, user["role"])
    return session, user.get("companyId")


def publish(recruiter, title, **fields):
    result = api(recruiter, "/recruiter/jobs", {
        "title": title,
        "salary": "10–15K",
        "city": "杭州",
        "district": "西湖区",
        "experience": "1–3年",
        "education": "本科",
        "category": "互联网/技术",
        "channel": "社会招聘",
        "skills": "SQL",
        "description": "虚构的搜索验收职位。",
        "requirements": "熟悉文档整理。",
    } | fields)
    assert result["status"] == "PENDING", result
    return result["id"]


def approve(admin, job_id):
    result = api(admin, f"/admin/jobs/{job_id}", {"status": "OPEN", "note": "虚构职位验收"}, "PATCH")
    assert result["status"] == "OPEN", result


def set_company_status(admin, company_id, status):
    result = api(admin, "/actions/companyStatus", {
        "id": company_id, "status": status, "reason": "虚构企业搜索验收",
    })
    assert result["ok"], result


def healthy():
    try:
        return es("/_cluster/health")["status"] in ("yellow", "green")
    except subprocess.CalledProcessError:
        return False


def exercise():
    guest = client()
    admin, _ = login("admin", "ADMIN")
    qinghe, qinghe_id = login("qinghe.hr", "RECRUITER")
    xinghe, _ = login("xinghe.hr", "RECRUITER")
    marker = "zhiproof" + secrets.token_hex(6)
    wait_for("initial Elasticsearch search", lambda: search(guest, marker) == ("elasticsearch", []))

    # Publish the body-only match first so sorting by ID would give the opposite result.
    body_match = publish(xinghe, f"{marker} 资料维护", skills="Java",
                         description="负责虚构的数据库与后端服务。")
    title_match = publish(qinghe, f"{marker} Java 后端工程师",
                          city="上海", district="徐汇区", experience="3–5年",
                          education="硕士", category="校园/实习", channel="校园招聘")
    java_only = publish(qinghe, f"{marker} Java 文档工程师")
    javascript = publish(qinghe, f"{marker} JavaScript 后端工程师")
    replay = publish(qinghe, f"{marker} 恢复记录员")

    assert document(title_match) is None, "pending job was already indexed"
    check_search(guest, marker, "elasticsearch", [])
    for job_id in [body_match, title_match, java_only, javascript]:
        approve(admin, job_id)

    wait_for("approved jobs in Elasticsearch",
             lambda: all(document(job_id) for job_id in [body_match, title_match, java_only, javascript]))
    assert {"java", marker} <= set(document(title_match)["title"])
    assert document(replay) is None, "unapproved job was indexed"

    query = f"{marker} Java backend"
    ranked = [title_match, body_match]
    filters = {
        "city": "上海", "district": "徐汇区", "experience": "3–5年", "education": "硕士",
        "category": "校园/实习", "channel": "校园招聘", "company_id": qinghe_id,
    }
    for name, value in filters.items():
        check_search(guest, query, "elasticsearch", [title_match], **{name: value})
    check_search(guest, query, "elasticsearch", [title_match], **filters)
    check_search(guest, query, "elasticsearch", ranked)
    check_search(guest, f"{marker} JS backend", "elasticsearch", [javascript])
    print("PASS multiword matching, independent filters, Java and JS terms, title ranking and approval", flush=True)

    physical_index = index_name()
    compose("stop", "-t", "10", "search")
    try:
        check_search(guest, query, "database", ranked)
        closed = api(qinghe, "/actions/jobStatus", {"id": title_match, "status": "CLOSED"})
        assert closed["ok"], closed
        approve(admin, replay)
        check_search(guest, query, "database", [body_match])
        check_search(guest, f"{marker} 恢复记录员", "database", [replay])
        fallback = api(guest, "/jobs/search?" + urlencode({"q": f"{marker} 恢复记录员", "mode": "hybrid"}))
        assert fallback["source"] == "database" and fallback["semanticSource"] == "unavailable", fallback
        assert [job["id"] for job in fallback["items"]] == [replay] and not fallback["semanticIds"], fallback
    finally:
        compose("start", "search")

    wait_for("Elasticsearch cluster health", healthy)
    wait_for("outage changes replayed into Elasticsearch",
             lambda: document(replay) and document(title_match) is None)
    assert index_name() == physical_index
    wait_for("Elasticsearch search after recovery",
             lambda: search(guest, f"{marker} 恢复记录员") == ("elasticsearch", [replay]))
    check_search(guest, query, "elasticsearch", [body_match])
    print("PASS database fallback and Elasticsearch replay after an outage", flush=True)

    # Keep the Elasticsearch documents stale while checking the database visibility rule.
    settings = "/" + physical_index + "/_settings"
    es(settings, "PUT", {"index.blocks.write": True})
    try:
        set_company_status(admin, qinghe_id, "DISABLED")
        assert document(replay) is not None and document(javascript) is not None
        check_search(guest, marker, "elasticsearch", [body_match])
    finally:
        es(settings, "PUT", {"index.blocks.write": False})

    wait_for("all disabled company jobs removed from Elasticsearch",
             lambda: all(document(job_id) is None for job_id in [java_only, javascript, replay]))
    set_company_status(admin, qinghe_id, "ACTIVE")
    wait_for("restored company jobs indexed", lambda: document(replay) and document(javascript))
    print("PASS immediate SQL filtering and index updates for a disabled company", flush=True)

    es("/" + physical_index, "DELETE")
    # During creation the alias can already exist while its primary shard is still starting.
    # Assert usable public search before inspecting the rebuilt shard directly.
    wait_for("deleted index automatically rebuilt",
             lambda: search(guest, query) == ("elasticsearch", [body_match])
             and document(body_match) and document(replay))
    check_search(guest, query, "elasticsearch", [body_match])
    check_search(guest, f"{marker} 恢复记录员", "elasticsearch", [replay])
    assert document(title_match) is None
    print("PASS missing index automatically rebuilt from current database rows", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--disposable-compose", action="store_true",
                        help="confirm that the running stack holds disposable synthetic data")
    options = parser.parse_args()
    github_linux = os.getenv("GITHUB_ACTIONS") == "true" and os.getenv("RUNNER_OS") == "Linux"
    if not github_linux and not options.disposable_compose:
        parser.error("requires a disposable CI stack or explicit --disposable-compose confirmation")
    exercise()


if __name__ == "__main__":
    main()
