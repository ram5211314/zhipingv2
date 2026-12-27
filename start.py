"""Run a local demo from project builds or the portable directory."""
from pathlib import Path
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.request
import webbrowser

BASE = Path(__file__).resolve().parent
LOGS = BASE / ".local"
RELEASE = BASE / "runtime"


def local_h2_url(path):
    # The Windows launcher may stop Java immediately after a successful write.
    # Flush each local commit before acknowledging it to the browser.
    return f"jdbc:h2:file:{path};MODE=MySQL;DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0"


def jar(module, project):
    packaged = RELEASE / f"{module}.jar"
    if packaged.is_file():
        return packaged
    matches = list((BASE / module / "target").glob(f"{project}-*.jar"))
    if len(matches) != 1:
        raise RuntimeError(f"请先构建 {module}，详见 README。")
    return matches[0]


def listening(port):
    with socket.socket() as sock:
        sock.settimeout(.4)
        return sock.connect_ex(("127.0.0.1", port)) == 0


def main():
    java = shutil.which("java")
    if not java:
        raise RuntimeError("需要 Java 21。")
    for port in (8090, 8080, 8091):
        if listening(port):
            raise RuntimeError(f"端口 {port} 正在使用，请先关闭占用该端口的服务。")
    server = jar("server", "zhiping")
    gateway = jar("gateway", "gateway")
    LOGS.mkdir(exist_ok=True)
    processes = []
    def launch(name, args):
        env = os.environ.copy()
        if name == "server" and not env.get("SPRING_PROFILES_ACTIVE"):
            env.setdefault("SPRING_DATASOURCE_URL", local_h2_url("./.local/zhiping"))
        if name != "ai":
            env.pop("DEEPSEEK_API_KEY", None)
        else:
            # The local distribution can supply PDF support without touching global packages.
            env["PYTHONPATH"] = os.pathsep.join(str(path) for path in
                                               [RELEASE / "python", LOGS / "python", BASE / "ai"])
            for key in ("ZHIPING_MYSQL_USER", "ZHIPING_MYSQL_URL", "ZHIPING_MYSQL_PASSWORD"):
                env.pop(key, None)
        if name == "gateway":
            env.pop("SPRING_PROFILES_ACTIVE", None)
        with (LOGS / (name + ".log")).open("ab") as log:
            process = subprocess.Popen(args, cwd=BASE if name != "server" or RELEASE.is_dir() else BASE / "server",
                                       env=env, stdout=log, stderr=subprocess.STDOUT)
        processes.append((name, process))

    try:
        launch("server", [java, "-Xmx384m", "-jar", str(server)])
        launch("gateway", [java, "-Xmx256m", "-jar", str(gateway)])
        launch("ai", [sys.executable, "-m", "uvicorn", "service:app", "--app-dir", "ai",
                      "--host", "127.0.0.1", "--port", "8091", "--no-access-log"])
        print("正在启动智聘云图…", flush=True)
        url = "http://127.0.0.1:8090/"
        for attempt in range(120):
            for name, proc in processes:
                if proc.poll() is not None:
                    raise RuntimeError(f"{name} 启动失败，请查看 .local/{name}.log。")
            if listening(8091) and listening(8090) and listening(8080):
                try:
                    req = urllib.request.Request(url + "api/jobs", headers={"X-Zhiping-Request": "web"})
                    with urllib.request.urlopen(req, timeout=3) as response:
                        if response.status == 200 and response.read().strip() != b"[]":
                            break
                except OSError:
                    pass
            time.sleep(1)
        else:
            raise RuntimeError("启动超时，请查看 .local 日志。")
        print(f"已启动 {url}   按 Ctrl+C 停止服务。", flush=True)
        if "--no-browser" not in sys.argv:
            webbrowser.open(url)
        while all(proc.poll() is None for _, proc in processes):
            time.sleep(1)
        raise RuntimeError("一项服务已退出，请查看 .local 日志。")
    finally:
        for _, proc in reversed(processes):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=6)
                except subprocess.TimeoutExpired:
                    proc.kill()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("已停止。")
    except (OSError, RuntimeError) as error:
        print(error)
        sys.exit(1)
