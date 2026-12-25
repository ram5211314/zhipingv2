"""Prove queue durability and idempotency on the disposable Actions stack."""
import os
from pathlib import Path
import runpy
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
    finally:
        compose("start", "kafka")

    result = wait_for("Kafka replay", lambda: read(id, "SUCCEEDED"))
    assert content in result["result"]["draft"] and result["attempts"] == 1, result
    assert call(owner, "/resume")["version"] == version
    compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server",
            "kafka:9092", "--topic", "zhiping.resume.parse.v1",
            "--property", "parse.key=true", "--property", "key.separator=:",
            stdin=f"{id}:{id}\n")
    time.sleep(3)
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
