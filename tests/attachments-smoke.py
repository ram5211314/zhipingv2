"""Check private resume attachments on the disposable Linux Actions stack."""

import http.cookiejar
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.error import HTTPError
from urllib.request import HTTPCookieProcessor, Request, build_opener
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]


def client():
    return build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))


def call(session, path, method="GET", payload=None, expected=200, *, raw=False, content_type=None):
    base = "http://127.0.0.1:" + os.getenv("WEB_PORT", "8090")
    headers = {"X-Zhiping-Request": "web"}
    if payload is not None:
        headers["Content-Type"] = content_type or "application/json"
        if content_type is None:
            payload = json.dumps(payload).encode()
    request = Request(base + "/api" + path, method=method, headers=headers, data=payload)
    try:
        response = session.open(request, timeout=25)
    except HTTPError as error:
        response = error
    with response:
        body = response.read()
        assert response.status == expected, (method, path, response.status, expected, body[:240])
        assert response.headers.get("X-Request-Id"), "expected the gateway request ID"
        if raw:
            return body, response.headers
        return json.loads(body) if body else None


def login(username):
    session = client()
    user = call(session, "/session", "POST", {"username": username, "password": "demo-zhire"})["user"]
    assert user["id"], user
    return session


def upload(session, name, content_bytes):
    boundary = "zhiping-" + uuid4().hex
    head = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\n"
            "Content-Type: text/plain\r\n\r\n").encode()
    body = head + content_bytes + f"\r\n--{boundary}--\r\n".encode()
    result = call(session, "/files", "POST", body, content_type="multipart/form-data; boundary=" + boundary)
    assert result == {"ok": True, "id": result["id"], "name": name, "size": len(content_bytes)}, result
    return result["id"]


def compose(*args):
    return subprocess.run(["docker", "compose", *args], cwd=ROOT, check=True, capture_output=True,
                          encoding="utf-8", timeout=40).stdout.strip()


def assert_download(session, path, content):
    body, headers = call(session, path, raw=True)
    assert body == content, (path, body[:100])
    assert "no-store" in headers["Cache-Control"]
    assert headers["Content-Disposition"].startswith("attachment;")
    assert headers["X-Content-Type-Options"] == "nosniff"


def exercise():
    owner = login("candidate")
    other = login("demo.jiaqing")
    qinghe = login("qinghe.hr")
    xinghe = login("xinghe.hr")
    original = "虚构附件原稿 · Python 和 SQL".encode()
    replacement = "虚构附件新版 · Java 和 Git".encode()
    file_id = upload(owner, "original.txt", original)

    row = compose("exec", "-T", "db", "sh", "-ec",
                  'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE" -e "$1"',
                  "db-fixture", "SELECT f.size, OCTET_LENGTH(f.data), o.object_key "
                  "FROM resume_files f JOIN resume_file_objects o ON o.file_id=f.id "
                  f"WHERE f.id={int(file_id)}")
    size, blob_size, key = row.split("\t")
    assert (int(size), int(blob_size)) == (len(original), 0), row
    assert re.fullmatch(r"resumes/[0-9a-f-]{36}", key), key
    status = compose("exec", "-T", "server", "sh", "-ec",
                     'exec curl -sS --max-time 10 -o /dev/null -w "%{http_code}" '
                     '"$ZHIPING_S3_ENDPOINT/$ZHIPING_S3_BUCKET/$1"', "s3-fixture", key)
    assert status == "403", f"anonymous object access returned {status}"

    assert_download(owner, f"/files/{file_id}", original)
    call(client(), f"/files/{file_id}", expected=401)
    call(other, f"/files/{file_id}", expected=404)
    call(qinghe, f"/files/{file_id}", expected=403)

    applied_jobs = {application["job_id"] for application in call(owner, "/applications")}
    company = call(qinghe, "/session")["user"]["companyId"]
    job_id = next(job["id"] for job in call(client(), "/jobs")
                  if job["company_id"] == company and job["id"] not in applied_jobs)
    application = call(owner, f"/jobs/{job_id}/applications", "POST", {"file_id": file_id})
    path = f"/applications/{application['id']}/file"
    assert_download(qinghe, path, original)
    call(other, path, expected=404)
    call(xinghe, path, expected=404)

    replacement_id = upload(owner, "replacement.txt", replacement)
    assert replacement_id != file_id
    retried = call(owner, f"/jobs/{job_id}/applications", "POST", {"file_id": replacement_id})
    assert retried["id"] == application["id"], retried
    assert_download(owner, f"/files/{replacement_id}", replacement)
    assert_download(owner, path, original)
    assert_download(qinghe, path, original)
    print("PASS private object with empty MySQL BLOB, scoped downloads and immutable application snapshot", flush=True)


if __name__ == "__main__":
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")
    exercise()
