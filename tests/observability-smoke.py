"""Exercise the actual gateway, tracing, failure signal and recovery on isolated fixtures."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import time
from uuid import UUID, uuid4

ROOT = Path(__file__).resolve().parents[1]
files = runpy.run_path(str(ROOT / "tests/attachments-smoke.py"))
wait_for = runpy.run_path(str(ROOT / "tests/tasks-smoke.py"))["wait_for"]
call, client, login = (files[key] for key in ("call", "client", "login"))


def exercise(stop, start, log_dir=None, report_path=None):
    docker = log_dir is None
    source = [] if docker else ["--log-dir", str(log_dir)]
    marker = "private" + uuid4().hex
    fake_id = str(uuid4())
    visitor = client()
    visitor.addheaders = [("X-Request-Id", fake_id), ("User-Agent", marker)]
    owner = login("candidate")
    admin = login("admin")

    def fetch(session, path, body=None, expected=200):
        raw, headers = call(session, path, "GET" if body is None else "POST", body, expected, raw=True)
        ids = headers.get_all("X-Request-Id")
        assert len(ids) == 1 and ids[0] == str(UUID(ids[0])) and ids[0] != fake_id
        return ids[0], json.loads(raw)

    def observe(*args, expected=0):
        proc = subprocess.run([sys.executable, "deploy/observe.py", *source, "--minutes", "2", *args],
                              cwd=ROOT, capture_output=True, timeout=45)
        assert proc.returncode == expected, ("observe", proc.returncode, proc.stderr[:240])
        assert marker.encode() not in proc.stdout
        return proc.stdout

    def events(trace, code=0):
        report = json.loads(observe("--json", "--trace", trace, "--check", expected=code))
        assert not report["truncated"] and report["services"]
        rows = report["events"]
        assert rows and all(row["id"] == trace and row["ms"] >= 0 for row in rows)
        for service in ("gateway", "server"):
            assert sum(r["kind"] == "in" and r["service"] == service for r in rows) == 1
        return rows

    def has(rows, service, status=200, peer="-"):
        return any((row["service"], row["status"], row["peer"]) == (service, status, peer) for row in rows)

    def parse(expected=200):
        return fetch(owner, "/ai/parse", {"resume": "虚构项目实习 " + marker}, expected)[0]

    auth_id, _ = fetch(visitor, "/session", {"username": "candidate", "password": marker}, 401)
    probe = fetch(visitor, "/jobs?q=" + marker)[0]
    with ThreadPoolExecutor(max_workers=4) as pool:
        ids = list(pool.map(lambda _: fetch(client(), "/jobs")[0], range(8)))
    assert len(set([probe, auth_id, *ids])) == 10
    ok = parse()
    chat, _ = fetch(owner, "/ai/chat", {"question": "我的投递进度 " + marker})
    time.sleep(.4)
    good = events(ok)
    assert has(good, "gateway") and has(good, "server") and has(good, "server", peer="ai") and has(good, "ai")
    assert has(events(auth_id), "gateway", 401) and has(events(chat), "ai")
    assert has(events(probe), "server")
    print("PASS gateway ID replacement, concurrent IDs, 401, Java -> FastAPI and shared chat trace", flush=True)

    if docker:
        def all_services():
            _, profile = fetch(owner, "/workspace")
            _, stats = fetch(admin, "/workspace")
            return (profile.get("identitySource") == "users-service"
                    and profile.get("resumeFilesSource") == "resumes-service"
                    and profile.get("fairSource") == "fairs-service"
                    and profile.get("noticeSource") == "notifications-service"
                    and profile.get("companySource") == "companies-service"
                    and stats.get("stats", {}).get("source") == "analytics-service")

        wait_for("registered HTTP peers", all_services)
        traces = [fetch(owner, "/workspace")[0], fetch(admin, "/workspace")[0],
                  fetch(owner, "/applications")[0], fetch(visitor, "/jobs/search?q=Java")[0]]
        file_id = files["upload"](owner, "trace.txt", ("虚构附件 " + marker).encode())
        queued, task = fetch(owner, "/ai/parse/tasks", {"file_id": file_id}, 202)
        wait_for("asynchronous trace", lambda: call(owner, "/ai/parse/tasks/" + task["id"])["status"] == "SUCCEEDED")
        assert has(events(queued), "ai")
        joined = [row for trace in traces for row in events(trace)]
        for peer in ("analytics", "users", "companies", "fairs", "notifications", "jobs", "resumes", "applications"):
            assert has(joined, peer) and has(joined, "server", peer=peer), peer
        assert has(joined, "server", peer="search")
        print("PASS all 8 independent services, Elasticsearch and original request across Kafka parsing", flush=True)

    def resources(label):
        if not docker:
            return
        ids = subprocess.check_output(["docker", "compose", "ps", "-q", "--status", "running"], cwd=ROOT).split()
        assert ids
        print("OBS RESOURCE " + label, flush=True)
        subprocess.run(["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.MemUsage}} {{.CPUPerc}}",
                        *[i.decode() for i in ids]], cwd=ROOT, check=True, timeout=35)

    resources("ready")
    try:
        stop()
        failed = parse(503)
        time.sleep(.4)
        outage = events(failed, 1)
        assert has(outage, "gateway", 503) and has(outage, "server", 503)
        assert any(e["peer"] == "ai" and e["status"] in (502, 504)
                   and e["reason"] in ("unavailable", "timeout") for e in outage)
        assert any(e["id"] == failed for e in json.loads(observe("--json", "--errors"))["events"])
        metrics = observe("--prometheus")
        assert b"zhiping_http_p95_seconds" in metrics and b"zhiping_http_server_errors" in metrics
        assert failed.encode() not in metrics
        resources("ai-offline")
        print("PASS dependency failure, user-facing 503, nonzero check, error search and bounded metrics", flush=True)
    finally:
        start()

    def ready():
        try:
            return parse()
        except (AssertionError, OSError):
            return None

    recovered = wait_for("successful requests after restart", ready)
    time.sleep(.5)
    assert has(events(recovered), "ai")
    if docker:
        logs = subprocess.check_output(["docker", "compose", "logs", "--no-color", "--since", "10m",
                                        "server", "gateway", "ai", "users", "jobs"], cwd=ROOT, timeout=40)
    else:
        logs = b"\n".join(f.read_bytes() for f in Path(log_dir).glob("*.log"))
    structured = b"\n".join(line for line in logs.splitlines() if b"ZP_HTTP " in line)
    assert marker.encode() not in logs and fake_id.encode() not in structured
    for secret in (b"demo-zhire", b"Bearer ", b"ZHIPING_SESSION", b"X-Zhiping-Service-Token", b"?q="):
        assert secret not in structured
    assert all(value.encode() in structured for value in ids)
    if report_path:
        subprocess.run([sys.executable, "deploy/report.py", *source, "--minutes", "2", "--output", str(report_path)],
                       cwd=ROOT, check=True, timeout=70)
        page = Path(report_path).read_text("utf-8")
        assert failed in page and marker not in page
        if docker:
            assert "<td>db</td>" in page and "MiB / " in page and "<td>kafka</td>" in page
            print("PASS HTML trace timeline, Compose service status and live resource sample", flush=True)
    print("PASS recovery and privacy checks on password, cookie, URL, resume, chat and spoofed request ID", flush=True)
    return failed


if __name__ == "__main__":
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux Actions stack.")
    exercise(lambda: files["compose"]("stop", "-t", "10", "ai"),
             lambda: files["compose"]("start", "ai"), report_path=ROOT / ".local" / "observability.html")
