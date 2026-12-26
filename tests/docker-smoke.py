"""End-to-end check on a fresh Compose stack in CI. Use only fictitious data."""
import http.cookiejar
import json
import os
import re
import runpy
import sys
import urllib.request
from pathlib import Path

base = "http://127.0.0.1:" + os.getenv("WEB_PORT", "8090")
mode = sys.argv[1]
assert mode in ("write", "verify")


def client():
    return urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))


def api(session, path, payload=None, method=None):
    request = urllib.request.Request(base + "/api" + path, method=method,
        headers={"X-Zhiping-Request": "web", "Content-Type": "application/json"},
        data=None if payload is None else json.dumps(payload).encode())
    with session.open(request, timeout=15) as response:
        assert response.headers.get("X-Request-Id")
        return json.load(response)


guest = client()
page = guest.open(base + "/", timeout=10).read().decode()
asset = re.search(r'src="(/assets/[^"]+\.js)"', page).group(1)
assert len(guest.open(base + asset, timeout=10).read()) > 1000
jobs = api(guest, "/jobs")
assert jobs
for username, role in [("admin", "ADMIN"), ("qinghe.hr", "RECRUITER"), ("candidate", "CANDIDATE")]:
    session = client()
    user = api(session, "/session", {"username": username, "password": "demo-zhire"})["user"]
    assert user["role"] == role
    workspace = api(session, "/workspace")
    assert workspace["companies"]
    if role == "ADMIN" and workspace["stats"]["source"] != "analytics-service":
        wait_for = runpy.run_path(str(Path(__file__).with_name("tasks-smoke.py")))["wait_for"]
        wait_for("initial admin analytics discovery",
                 lambda: api(session, "/workspace")["stats"]["source"] == "analytics-service")

marker = "Docker 持久化验证 · 虚构简历"
resume = api(session, "/resume")
cookie_file = Path(".local/ci-session")
if mode == "write":
    resume = api(session, "/resume", {"version": resume["version"], "content": marker}, "PUT")
    parsed = api(session, "/ai/parse", {"resume": marker})
    assert parsed["draft"].startswith(marker) and parsed["draft_id"]
    cookie_file.parent.mkdir(mode=0o700, exist_ok=True)
    jar = http.cookiejar.MozillaCookieJar(str(cookie_file))
    remembered = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    api(remembered, "/session", {"username": "candidate", "password": "demo-zhire"})
    jar.save(ignore_discard=True)
else:
    jar = http.cookiejar.MozillaCookieJar(str(cookie_file))
    jar.load(ignore_discard=True)
    cookie_file.unlink()
    remembered = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    assert api(remembered, "/session")["user"]["role"] == "CANDIDATE"
    draft = api(remembered, "/ai/draft")["draft"]
    assert draft["draft"].startswith(marker)
    path = "/ai/draft/" + draft["draft_id"]
    saved = api(remembered, path + "/confirm", {"content": marker + " 已确认"})
    assert saved["version"] == resume["version"] + 1
    assert api(session, "/ai/draft")["draft"] is None
    print("PASS persisted Redis session and confirmed MongoDB draft")
assert resume["content"] == marker
assert api(session, "/ai/chat", {"question": "我的投递进度"})["text"]
print("PASS", mode, "assets, roles, gateway, MySQL, independent analytics and offline assistant")
