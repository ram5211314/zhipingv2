"""Prove queue durability and idempotency on the disposable Actions stack."""
import os
from pathlib import Path
import runpy
import secrets
import subprocess
import time


def compose(*args, stdin=None):
    subprocess.run(["docker", "compose", *args], check=True, text=True, input=stdin, timeout=50)


def wait_for(name, check, seconds=125):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if result := check():
            return result
        time.sleep(1)
    raise AssertionError("Timed out waiting for " + name)


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("RUNNER_OS") != "Linux":
        raise SystemExit("Use the disposable Linux GitHub Actions stack.")
    helpers = runpy.run_path(str(Path(__file__).with_name("attachments-smoke.py")))
    login, upload, call = (helpers[k] for k in ["login", "upload", "call"])
    owner = login("candidate")
    other = login("demo.jiaqing")
    content = "工作经历：维护虚构项目的 Python 和 SQL 服务。"
    file_id = upload(owner, "queued.txt", content.encode())
    version = call(owner, "/resume")["version"]
    prefix = "/ai/parse/tasks"
    search = runpy.run_path(str(Path(__file__).with_name("search-smoke.py")))
    recruiter, admin = login("qinghe.hr"), login("admin")
    title = "虚构岗位" + secrets.token_hex(4)
    job_id = search["publish"](recruiter, title)
    search["approve"](admin, job_id)
    wait_for("index after approval", lambda: search["document"](job_id))
    assert "Processed Kafka job index trigger" in helpers["compose"]("logs", "server")
    print("PASS Kafka consumer triggered the existing index worker", flush=True)

    def notices(session, text):
        return sum(n["content"] == text for n in call(session, "/workspace")["notices"])

    candidate_notice = f"你已成功投递「{title}」"
    recruiter_notice = f"「{title}」收到一份新投递"

    def delivery_counts():
        return notices(owner, candidate_notice), notices(recruiter, recruiter_notice)

    def duplicate(topic, key, value):
        compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server",
                "kafka:9092", "--topic", topic, "--property", "parse.key=true",
                "--property", "key.separator=:", stdin=f"{key}:{value}\n")

    def enqueue():
        return call(owner, prefix, "POST", {"file_id": file_id}, expected=202)

    def read(id, wanted=None):
        data = call(owner, prefix + "/" + id)
        if wanted and data["status"] != wanted:
            assert data["status"] != "FAILED", data
            return None
        return data

    compose("stop", "-t", "10", "kafka")
    try:
        first = enqueue()
        id = first["id"]
        assert first["status"] == "QUEUED" and enqueue()["id"] == id, first
        call(other, prefix + "/" + id, expected=404)
        assert call(owner, prefix + f"/latest?file_id={file_id}")["id"] == id
        applied = call(owner, f"/jobs/{job_id}/applications", "POST", {"file_id": file_id})
        assert applied["status"] == "SUBMITTED" and delivery_counts() == (0, 0)
        notice_id = helpers["compose"]("exec", "-T", "db", "sh", "-ec",
            'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --default-character-set=utf8mb4 -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE" -e "$1"',
            "notice-fixture", f"select id from notice_tasks where content='{candidate_notice}'")
        assert notice_id.isdigit(), notice_id
    finally:
        compose("start", "kafka")

    result = wait_for("Kafka replay", lambda: read(id, "SUCCEEDED"))
    assert content in result["result"]["draft"] and result["attempts"] == 1, result
    assert call(owner, "/resume")["version"] == version
    wait_for("both application notices", lambda: delivery_counts() == (1, 1))
    duplicate("zhiping.business.tasks.v1", "notice", notice_id)
    duplicate("zhiping.resume.parse.v1", id, id)
    time.sleep(3)
    assert delivery_counts() == (1, 1)
    print("PASS Kafka replay of candidate and company notices without duplicate delivery", flush=True)
    assert read(id)["attempts"] == result["attempts"] and read(id)["result"] == result["result"]
    saved = call(owner, prefix + f"/{id}/confirm", "POST", {"content": content})
    assert saved["version"] == version + 1
    assert read(id)["status"] == "CONFIRMED"
    print("PASS Kafka outage recovery, duplicate submission and delivery, explicit confirmation", flush=True)

    compose("stop", "-t", "5", "objects")
    try:
        retry = enqueue()["id"]
        def queued_retry():
            current = read(retry)
            return current["status"] == "QUEUED" and current["attempts"] >= 1
        wait_for("object read failure", queued_retry, seconds=45)
    finally:
        compose("start", "objects")
    restored = wait_for("object storage retry", lambda: read(retry, "SUCCEEDED"))
    assert restored["attempts"] >= 2, restored
    call(owner, "/resume", "PUT", {"version": saved["version"], "content": "先保存的虚构简历新版"})
    call(owner, prefix + f"/{retry}/confirm", "POST", {"content": "过期的草稿"}, expected=409)
    assert call(owner, "/resume")["content"] == "先保存的虚构简历新版"
    call(owner, prefix + f"/{retry}", "DELETE")
    assert read(retry)["status"] == "DISCARDED"
    print("PASS bounded retry after object storage outage and stale draft protection", flush=True)


if __name__ == "__main__":
    main()
