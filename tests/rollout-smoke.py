"""Cross-release exercise on the disposable, controlled Linux runner only."""
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import ssl
import subprocess
import sys
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OLD = ROOT / ".local/previous"
TOOL = ROOT / "deploy/rollout.py"
NEW = ROOT / "update"
BAD = ROOT / ".local/broken"
OPS = runpy.run_path(str(TOOL))
wait = runpy.run_path(str(ROOT / "tests/search-smoke.py"))["wait_for"]


def sql(statement):
    return OPS["compose"]("exec", "-T", "db", "sh", "-ec",
                          'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u zhiping -NB zhiping -e "$1"',
                          "sql", statement)


def invoke(code, *args):
    start = time.monotonic()
    result = subprocess.run([sys.executable, str(TOOL), *args], timeout=840, text=True, capture_output=True)
    print(result.stdout.strip(), result.stderr.strip(), flush=True)
    assert result.returncode == code, (args[0], result.returncode)
    print(f"PASS {args[0]} exit={code} elapsed={time.monotonic()-start:.1f}s", flush=True)
    return result.stdout + result.stderr


def exercise():
    os.chdir(OLD)
    context = ssl.create_default_context(cafile="test.pem")
    private = [Path(x) for x in (".env", ".private/fullchain.pem", ".private/privkey.pem", ".private/accounts")]
    hashes = [OPS["checksum"](p) for p in private]
    passwords = dict(line.split("=") for line in private[-1].read_text().splitlines())
    cookies = {}

    def api(path, name="candidate", payload=None, method=None, expected=200, upload=None):
        conn = http.client.HTTPSConnection("127.0.0.1", 8090, timeout=20, context=context)
        try:
            headers = {"X-Zhiping-Request": "web", "Origin": "https://127.0.0.1:8090"}
            if name in cookies:
                headers["Cookie"] = cookies[name]
            body = None
            if upload is not None:
                boundary = secrets.token_hex(16)
                headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
                body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="resume.txt"\r\n'
                        'Content-Type: text/plain\r\n\r\n').encode() + upload + f"\r\n--{boundary}--\r\n".encode()
            elif payload:
                body = json.dumps(payload)
                headers["Content-Type"] = "application/json"
            conn.request(method or ("POST" if body else "GET"), "/api" + path, body, headers)
            resp = conn.getresponse()
            data = resp.read()
            assert resp.status == expected, (path, resp.status, expected)
            assert resp.getheader("Strict-Transport-Security") == "max-age=86400"
            if path == "/session" and payload:
                cookies[name] = resp.getheader("Set-Cookie").split(";")[0]
                assert cookies[name].startswith("__Host-ZHIPING_SESSION=")
            if path.startswith("/files/") or path.endswith("/file"):
                return data
            return json.loads(data) if data else None
        finally:
            conn.close()

    def ready():
        assert all(OPS["healthy"](row) for row in OPS["containers"]().values())
        profile = api("/workspace")
        return (profile.get("identitySource") == "users-service" and
                profile.get("resumeFilesSource") == "resumes-service" and
                profile.get("noticeSource") == "notifications-service" and
                profile.get("fairSource") == "fairs-service" and
                profile.get("companySource") == "companies-service" and
                api("/workspace", "admin").get("stats", {}).get("source") == "analytics-service")

    for name, password in passwords.items():
        api("/session", name, {"username": name, "password": password})
    wait("eight-service registration", ready)
    marker = "rollout" + secrets.token_hex(6)
    job = api("/recruiter/jobs", "qinghe.hr", {
        "title": marker + " 运维工程师", "salary": "10–15K", "city": "杭州", "district": "西湖区",
        "experience": "1–3年", "education": "本科", "category": "互联网/技术", "channel": "社会招聘",
        "skills": "SQL", "description": "虚构的升级测试岗位。", "requirements": "熟悉 SQL。",
    })["id"]
    api(f"/admin/jobs/{job}", "admin", {"status": "OPEN", "note": "虚构验收"}, "PATCH")
    content = ("虚构实习经历，开发 Python 和 SQL 项目 " + marker).encode()
    file_id = api("/files", upload=content)["id"]
    applied = api(f"/jobs/{job}/applications", payload={"file_id": file_id})
    path = f"/applications/{applied['id']}/file"
    original = api("/resume")
    files = {file_id: content}

    def indexed():
        result = api("/jobs/search?q=" + marker)
        return result["source"] == "elasticsearch" and [row["id"] for row in result["items"]] == [job]

    def hold(file):
        # Freeze one genuine queued task across the maintenance interval, even on a fast runner.
        OPS["compose"]("stop", "-t", "10", "kafka")
        task = api("/ai/parse/tasks", payload={"file_id": file}, expected=202)
        key = task["id"]
        assert task["status"] == "QUEUED" and re.fullmatch("[a-f0-9]{32}", key)
        sql(f"UPDATE resume_parse_tasks SET available_at=available_at+3600000 WHERE id='{key}'")
        OPS["compose"]("start", "kafka")
        wait("broker readiness", lambda: OPS["healthy"](OPS["containers"]()["kafka"]))
        assert api("/ai/parse/tasks/" + key)["status"] == "QUEUED"
        return key

    def release(key):
        assert api("/ai/parse/tasks/" + key)["status"] == "QUEUED"
        sql(f"UPDATE resume_parse_tasks SET available_at=0, publish_lease_until=NULL, published_at=NULL "
            f"WHERE id='{key}' AND status='QUEUED'")
        def parsed():
            row = api("/ai/parse/tasks/" + key)
            return row if row["status"] == "SUCCEEDED" else None
        result = wait("Kafka task", parsed)
        assert result["attempts"] == 1 and marker in result["result"]["draft"]
        print("PASS pending Kafka task completed once after version change", flush=True)

    wait("initial Elasticsearch index", indexed)
    initial = OPS["containers"]()
    current = {name: initial[name][0] for name in OPS["APPS"]}
    updated = {k: "sha256:" + v[-64:] for k, v in json.loads((NEW / "manifest.json").read_text())["images"].items()}
    assert all(current[k] != updated[k] for k in current)

    def verify(expected, resume):
        wait("discovery after change", ready)
        rows = OPS["containers"]()
        assert len(rows) == 18 and all(rows[k][0] == v for k, v in expected.items())
        assert all(rows[k][1] == initial[k][1] for k in OPS["INFRA"])
        assert [OPS["checksum"](p) for p in private] == hashes
        assert api("/resume") == resume
        for key, data in files.items():
            assert api(f"/files/{key}") == data
        assert api(path, "qinghe.hr") == content
        api(path, "xinghe.hr", expected=404)
        wait("Elasticsearch after change", indexed)
        print("PASS 11 image IDs, 7 unchanged infrastructure containers, TLS, Redis sessions, "
              "resume, private objects, tenant boundaries and search", flush=True)

    verify(current, original)
    assert "Manifest checksum mismatch" in invoke(2, "apply", NEW, "0"*64)
    assert OPS["containers"]() == initial
    print("PASS invalid update refused before downtime", flush=True)
    failed = invoke(1, "apply", BAD, OPS["checksum"](BAD / "manifest.json"))
    assert "AUTO-ROLLBACK verified" in failed and "gateway" in failed
    verify(current, original)
    assert sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
               "AND table_name='parse_request_traces'") == "1"
    print("PASS failed gateway after additive migration restored the old release", flush=True)

    key = hold(file_id)
    invoke(0, "apply", NEW, OPS["checksum"](NEW / "manifest.json"))
    verify(updated, original)
    release(key)
    modified = api("/resume", payload={"content": original["content"] + "\n虚构升级后写入 " + marker,
                                       "version": original["version"]}, method="PUT")
    assert modified["version"] == original["version"] + 1
    extra = content + b" after update"
    other = api("/files", upload=extra)["id"]
    files[other] = extra
    queued = hold(other)
    invoke(0, "rollback")
    verify(current, modified)
    release(queued)
    assert api("/ai/parse/tasks/" + key)["attempts"] == 1
    snapshots = list(Path("backups").glob("zhiping-*"))
    assert len(snapshots) == 3 and not Path(".rollout/pending.json").exists()
    for snapshot in snapshots:
        assert (snapshot / "layout").read_text().strip() == "https-full"
        with zipfile.ZipFile(snapshot / "objects.zip") as z:
            assert z.testzip() is None and z.read(str(file_id)) == content
    snapshot = Path(json.loads(Path(".rollout/previous.json").read_text())["snapshot"])
    with zipfile.ZipFile(snapshot / "objects.zip") as z:
        assert z.read(str(other)) == extra
    print("PASS manual rollback retained post-upgrade writes, three verified database and object backups", flush=True)

    # Reproduce an interruption between saving the last successful switch and clearing
    # its journal. Reuse the exact image IDs and restore the pre-rollback version.
    state = Path(".rollout/previous.json").read_bytes()
    Path(".rollout/pending.json").write_bytes(state)
    OPS["compose"]("stop", "-t", "15", "gateway")
    assert "Incomplete update" in invoke(2, "rollback")
    invoke(0, "recover")
    verify(updated, modified)
    assert not Path(".rollout/pending.json").exists()
    assert api("/ai/parse/tasks/" + queued)["attempts"] == 1
    print("PASS interrupted switch recovery with stopped gateway, no duplicate parsing", flush=True)


if __name__ == "__main__":
    if (os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux" or
            os.getenv("COMPOSE_PROJECT_NAME") != "zprollout" or not __debug__):
        raise SystemExit("Use the disposable Linux rollout runner.")
    exercise()
