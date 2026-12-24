"""End-to-end check on a fresh Compose stack in CI. Use only fictitious data."""
import http.cookiejar
import json
import os
import re
import sys
import urllib.request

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
    assert api(session, "/workspace")["companies"]

marker = "Docker 持久化验证 · 虚构简历"
resume = api(session, "/resume")
if mode == "write":
    resume = api(session, "/resume", {"version": resume["version"], "content": marker}, "PUT")
assert resume["content"] == marker
assert api(session, "/ai/parse", {"resume": marker})["draft"].startswith(marker)
assert api(session, "/ai/chat", {"question": "我的投递进度"})["text"]
print("PASS", mode, "assets, roles, gateway, database and offline assistant")
