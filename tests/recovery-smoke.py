"""Restore a real offline bundle under a new project on the disposable Actions runner."""
import hashlib
import os
from pathlib import Path
import runpy
import secrets
import shutil
import subprocess
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FILES = runpy.run_path(str(ROOT / "tests/attachments-smoke.py"))
SEARCH = runpy.run_path(str(ROOT / "tests/search-smoke.py"))
login, upload, call = (FILES[k] for k in ("login", "upload", "call"))
PROJECT = "zprestore-" + secrets.token_hex(5)
PORT = "18090"


def source(*cmd):
    return subprocess.check_output(cmd, cwd=ROOT, text=True, timeout=160).strip()


def query(sql):
    return source("docker", "compose", "exec", "-T", "db", "sh", "-ec",
                  'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u zhiping -NB zhiping -e "$1"', "sql", sql)


def exercise(folder):
    marker = "drill" + secrets.token_hex(6)
    owner = login("candidate")
    job = SEARCH["publish"](login("qinghe.hr"), marker + " 运维工程师")
    SEARCH["approve"](login("admin"), job)
    content = ("工作经历：参与虚构项目的 Python 和 SQL 开发 " + marker).encode()
    file_id = upload(owner, "restore.txt", content)
    original = call(owner, "/resume")
    applied = call(owner, f"/jobs/{job}/applications", "POST", {"file_id": file_id})
    path = f"/applications/{applied['id']}/file"
    FILES["assert_download"](login("qinghe.hr"), path, content)
    # Include an old inline file as well as private objects.
    inline_id = int(query("INSERT INTO resume_files(candidate_id,name,content_type,size,data) "
                          "SELECT id,'legacy.txt','text/plain',6,X'6c6567616379' FROM accounts "
                          "WHERE username='candidate'; SELECT LAST_INSERT_ID()"))
    source("docker", "compose", "stop", "-t", "10", "kafka")
    task = call(owner, "/ai/parse/tasks", "POST", {"file_id": file_id}, expected=202)
    assert task["status"] == "QUEUED"
    start = time.monotonic()
    snapshot = ROOT / source("bash", "deploy/backup.sh")
    duration = time.monotonic() - start
    assert (snapshot / "layout").read_text().strip() == "full"
    assert {p.name for p in snapshot.iterdir()} == {
        "layout", "database.sql.gz", "objects.tsv", "objects.zip", "SHA256SUMS"}
    with zipfile.ZipFile(snapshot / "objects.zip") as archive:
        assert archive.testzip() is None and archive.read(str(file_id)) == content
        print(f"PASS backup objects={len(archive.namelist())} seconds={duration:.1f}", flush=True)
    later = upload(owner, "later.txt", b"after snapshot")
    # Release must work with new credentials and only the files distributed to the operator.
    assert not (ROOT / "release/.env").exists()
    shutil.copytree(ROOT / "release", folder, dirs_exist_ok=True, copy_function=os.link)
    bundle = shutil.copytree(snapshot, folder / "snapshot")
    command = ["bash", "deploy/restore.sh", "snapshot", PROJECT, PORT]

    def rejected(reason):
        attempt = subprocess.run(command, cwd=folder, capture_output=True, text=True, timeout=25)
        assert attempt.returncode != 0 and reason in attempt.stderr, attempt.stderr[-400:]

    for name in ("database.sql.gz", "objects.zip", "objects.tsv"):
        with (bundle / name).open("ab") as stream:
            stream.write(b"corrupt")
        rejected("备份校验失败")
        shutil.copyfile(snapshot / name, bundle / name)
    assert not (folder / ".env").exists()
    print("PASS damaged SQL, objects and inventory refused before initialization", flush=True)
    source("docker", "compose", "down")
    target = ["docker", "compose", "-p", PROJECT]
    start = time.monotonic()
    try:
        subprocess.run(command, cwd=folder, check=True, timeout=580)
        ready = time.monotonic() - start
        assert (folder / ".env").read_bytes() != (ROOT / ".env").read_bytes()
        rejected("目标已存在")
        assert len(subprocess.check_output([*target, "ps", "-q"], cwd=folder).splitlines()) == 18
        os.environ.update(WEB_PORT=PORT, COMPOSE_PROJECT_NAME=PROJECT)
        call(owner, f"/files/{file_id}", expected=401)
        restored = login("candidate")
        assert call(restored, "/resume") == original
        FILES["assert_download"](restored, f"/files/{inline_id}", b"legacy")
        FILES["assert_download"](restored, f"/files/{file_id}", content)
        FILES["assert_download"](restored, path, content)
        FILES["assert_download"](login("qinghe.hr"), path, content)
        call(restored, f"/files/{later}", expected=404)
        call(login("demo.jiaqing"), f"/files/{file_id}", expected=404)
        call(login("xinghe.hr"), path, expected=404)
        print("PASS isolated 18 services, duplicate restore blocked, old session invalid, "
              f"private files and application snapshot verified sha256={hashlib.sha256(content).hexdigest()[:12]}",
              flush=True)

        def parsed():
            data = call(restored, "/ai/parse/tasks/" + task["id"])
            return data if data["status"] == "SUCCEEDED" else None

        result = SEARCH["wait_for"]("fresh Kafka replays pending work", parsed)
        assert result["attempts"] == 1 and marker in result["result"]["draft"]
        guest = FILES["client"]()
        SEARCH["wait_for"]("restored Elasticsearch index",
                           lambda: SEARCH["search"](guest, marker) == ("elasticsearch", [job]))
        print(f"PASS Kafka replay and Elasticsearch rebuild ready={ready:.1f}s "
              f"verified={time.monotonic()-start:.1f}s", flush=True)
        runpy.run_path(str(ROOT / "tests/https-smoke.py"))["exercise"](folder, int(PORT))
    finally:
        os.environ.pop("COMPOSE_PROJECT_NAME", None)
        os.environ.pop("WEB_PORT", None)
        if (folder / ".env").exists():
            subprocess.run([*target, "down"], cwd=folder, check=True, timeout=120)
    source("docker", "compose", "up", "-d", "--no-build", "--pull", "never", "--wait", "db")
    assert query(f"SELECT COUNT(*) FROM resume_files WHERE id={later}") == "1"
    assert query(f"SELECT status FROM resume_parse_tasks WHERE id='{task['id']}'") == "QUEUED"
    print("PASS source volume retains later upload and original task status", flush=True)


if __name__ == "__main__":
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")
    with tempfile.TemporaryDirectory(dir=ROOT / ".local") as directory:
        exercise(Path(directory))
