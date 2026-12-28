"""Upgrade the disposable restored stack, never a user's active deployment."""
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import ssl
import subprocess
import tempfile
import time


def request(port, context, path, expected=200, cookie=None, payload=None, method=None):
    connection = http.client.HTTPSConnection("127.0.0.1", port, timeout=12, context=context)
    try:
        headers = {"X-Zhiping-Request": "web"}
        if cookie:
            headers["Cookie"] = cookie
        if payload:
            headers.update({"Content-Type": "application/json", "Origin": f"https://127.0.0.1:{port}"})
        connection.request(method or ("POST" if payload else "GET"), path,
                           json.dumps(payload) if payload else None, headers)
        response = connection.getresponse()
        body = response.read()
        assert response.status == expected, (path, response.status, expected)
        assert response.getheader("Strict-Transport-Security") == "max-age=86400"
        assert response.getheader("X-Content-Type-Options") == "nosniff"
        if path.startswith("/api/"):
            assert "no-store" in response.getheader("Cache-Control", "")
            return json.loads(body) if body else None, response.getheader("Set-Cookie", "")
        return body, None
    finally:
        connection.close()


def check(port, cert, passwords):
    context = ssl.create_default_context(cafile=str(cert))

    def api(path, **kwargs):
        return request(port, context, path, **kwargs)

    page = api("/")[0].decode()
    bundle = api(re.search(r'src="(/assets/[^"]+\.js)"', page).group(1))[0]
    assert b"demo-zhire" not in bundle
    workspace = api("/api/workspace")[0]
    assert "demoLogin" not in workspace and workspace["companies"]
    try:
        request(port, ssl.create_default_context(), "/")
    except ssl.SSLCertVerificationError:
        pass
    else:
        raise AssertionError("Test certificate unexpectedly trusted")
    plain = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        plain.request("GET", "/")
        assert plain.getresponse().status >= 400
    except (ConnectionResetError, http.client.RemoteDisconnected):
        pass
    finally:
        plain.close()
    print("PASS trusted test TLS, rejected plaintext, untrusted certificate and no demo autofill", flush=True)
    for username in [*passwords, "demo.jiaqing", "demo.yunhao", "demo.xiaoman"]:
        api("/api/session", expected=401, payload={"username": username, "password": "demo-zhire"})
    api("/api/session", expected=401, payload={"username": "admin", "password": passwords["candidate"]})
    cookies = {}
    for name, role in {"candidate": "CANDIDATE", "qinghe.hr": "RECRUITER",
                       "xinghe.hr": "RECRUITER", "admin": "ADMIN"}.items():
        data, cookie = api("/api/session", payload={"username": name, "password": passwords[name]})
        assert data["user"]["role"] == role
        assert cookie.startswith("__Host-ZHIPING_SESSION=")
        attributes = {part.strip().lower() for part in cookie.split(";")[1:]}
        assert {"secure", "httponly", "samesite=strict", "path=/"} <= attributes
        assert not any(attr.startswith("domain=") for attr in attributes)
        cookies[name] = cookie.split(";")[0]
        assert api("/api/session", cookie=cookies[name])[0] == data
    api("/api/admin/jobs", cookie=cookies["candidate"], expected=403)
    api("/api/admin/jobs", cookie=cookies["admin"])
    api("/api/session", cookie=cookies["xinghe.hr"], method="DELETE")
    api("/api/session", cookie=cookies["xinghe.hr"], expected=401)
    print("PASS 7 demo passwords rejected, 4 unique credentials, secure host-only cookies, roles and logout", flush=True)
    return api, cookies


def exercise(folder, port):
    if os.getenv("GITHUB_ACTIONS") != "true" or not os.environ.get("COMPOSE_PROJECT_NAME", "").startswith("zprestore-"):
        raise SystemExit("Only use the isolated recovery runner")
    env = dict(os.environ, ZHIPING_IMAGES_READY="1")

    def run(*args, **kwargs):
        return subprocess.run(args, cwd=folder, env=env, check=True, timeout=240, **kwargs)

    previous = http.client.HTTPConnection("127.0.0.1", port, timeout=12)
    try:
        previous.request("POST", "/api/session", json.dumps({"username": "candidate", "password": "demo-zhire"}),
                         {"X-Zhiping-Request": "web", "Content-Type": "application/json"})
        response = previous.getresponse()
        assert response.status == 200
        old = response.getheader("Set-Cookie").split(";")[0]
    finally:
        previous.close()
    run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=localhost",
        "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost", "-keyout", "test.key", "-out", "test.pem",
        stderr=subprocess.DEVNULL)
    run("bash", "deploy/https.sh", "test.pem", "test.key")
    account_file = folder / ".private/accounts"
    passwords = dict(line.split("=") for line in account_file.read_text().splitlines())
    assert len(set(passwords.values())) == 4 and account_file.stat().st_mode & 0o007 == 0
    run("bash", "deploy/start.sh", "--https", "--full")
    env["COMPOSE_FILE"] += ":compose.https.yaml"
    api, cookies = check(port, folder / "test.pem", passwords)
    api("/api/session", cookie="__Host-ZHIPING_SESSION=" + old.split("=", 1)[1], expected=401)
    snapshot = folder / run("bash", "deploy/backup.sh", text=True, stdout=subprocess.PIPE).stdout.strip()
    assert (snapshot / "layout").read_text().strip() == "https-full"
    assert set(p.name for p in snapshot.iterdir()) == {
        "database.sql.gz", "objects.tsv", "objects.zip", "layout", "SHA256SUMS"}
    with tempfile.TemporaryDirectory(dir=folder) as target:
        shutil.copytree(folder / "deploy", Path(target) / "deploy")
        denied = subprocess.run(["bash", "deploy/restore.sh", str(snapshot), "zprestore-nohttps", "18091"],
                                cwd=target, capture_output=True, timeout=15, text=True)
        assert denied.returncode != 0 and "需要 HTTPS" in denied.stderr
    print("PASS demo session revoked, HTTPS backup marked and plain restore refused", flush=True)
    run("bash", "deploy/rotate.sh", "candidate")
    replacement = dict(line.split("=") for line in account_file.read_text().splitlines())["candidate"]
    assert replacement != passwords["candidate"]
    for _ in range(100):
        try:
            api("/api/jobs")
            break
        except (AssertionError, OSError, http.client.HTTPException):
            time.sleep(1)
    else:
        raise AssertionError("Credential rotation failed to restart server")
    api("/api/session", cookie=cookies["candidate"], expected=401)
    api("/api/session", payload={"username": "candidate", "password": passwords["candidate"]}, expected=401)
    api("/api/session", payload={"username": "candidate", "password": replacement})
    api("/api/session", cookie=cookies["admin"])
    print("PASS credential rotation revokes only changed account, other Redis session survives restart", flush=True)
