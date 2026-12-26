"""Run the isolated Windows demo, optionally with MySQL and analytics."""

import argparse
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import urllib.request
import webbrowser

from start import BASE, LOGS, RELEASE, jar, listening


HOST = "127.0.0.1"
REDIS_PORT = 16379
MONGO_PORT = 27027
MYSQL_PORT = 13336
ANALYTICS_PORT = 8092
PLUS = LOGS / "plus"
PLUS_LOGS = PLUS / "logs"
URL = f"http://{HOST}:8090/"


def executable(name, setting, candidates, install):
    override = os.environ.get(setting)
    if override:
        path = Path(override).expanduser()
        if path.is_file():
            return str(path.resolve())
        raise RuntimeError(f"{setting} 指向的程序不存在，请填写 {name} 的完整路径。")
    for candidate in [shutil.which(name), *candidates]:
        if candidate and Path(candidate).is_file():
            return str(Path(candidate).resolve())
    raise RuntimeError(f"找不到 {name}。{install}，或用 {setting} 指定程序路径。")


def check_ports(full=False):
    ports = (8090, 8080, 8091, REDIS_PORT, MONGO_PORT)
    if full:
        ports += (MYSQL_PORT, ANALYTICS_PORT)
    for port in ports:
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            try:
                sock.bind((HOST, port))
            except OSError as error:
                raise RuntimeError(f"本机端口 {port} 无法使用，请确认该端口空闲。") from error


def child_environment():
    blocked = {"DEEPSEEK_API_KEY", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
               "SERVER_ADDRESS", "SERVER_PORT"}
    return {key: value for key, value in os.environ.items()
            if not key.upper().startswith(("SPRING_", "ZHIPING_", "MYSQL_")) and key.upper() not in blocked}


def redis_command(password, *command):
    with socket.create_connection((HOST, REDIS_PORT), timeout=1) as connection:
        with connection.makefile("rb") as response:
            for arguments in (("AUTH", password), command):
                parts = [f"*{len(arguments)}\r\n".encode("ascii")]
                for argument in arguments:
                    value = argument.encode("ascii")
                    parts.extend((f"${len(value)}\r\n".encode("ascii"), value, b"\r\n"))
                connection.sendall(b"".join(parts))
                result = response.readline()
                if arguments[0] == "AUTH" and result != b"+OK\r\n":
                    raise RuntimeError("Redis 口令校验失败，请查看 Redis 日志。")
            return result


class Services:
    def __init__(self, env):
        self.env = env
        self.processes = []

    def launch(self, name, command, cwd=BASE, overrides=None):
        env = self.env | (overrides or {})
        # Java receives the console's Ctrl+C directly. Ctrl+Break triggers a JVM thread dump.
        group = 0 if name in ("server", "gateway", "analytics") else subprocess.CREATE_NEW_PROCESS_GROUP
        with (PLUS_LOGS / f"{name}.log").open("ab") as log:
            process = subprocess.Popen(
                command, cwd=cwd, env=env, stdin=subprocess.DEVNULL, stdout=log,
                stderr=subprocess.STDOUT, creationflags=group,
            )
        self.processes.append((name, process))

    def check(self):
        for name, process in self.processes:
            status = process.poll()
            if status is not None:
                raise RuntimeError(f"{name} 已退出（退出码 {status}），请查看 .local/plus/logs/{name}.log。")

    def wait(self, ready, label, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            self.check()
            try:
                if ready():
                    return
            except OSError:
                pass
            time.sleep(0.5)
        raise RuntimeError(f"{label} 启动超时，请查看 .local/plus/logs。")

    def stop(self, redis_password, mysql):
        for name, process in reversed(self.processes):
            if process.poll() is not None:
                continue
            try:
                if name == "redis":
                    redis_command(redis_password, "SHUTDOWN")
                elif name == "mysql":
                    mysql.stop()
                elif name not in ("server", "gateway", "analytics"):
                    process.send_signal(signal.CTRL_BREAK_EVENT)
                process.wait(timeout=8)
            except (OSError, RuntimeError, subprocess.TimeoutExpired):
                try:
                    if process.poll() is not None:
                        continue
                    process.terminate()
                    process.wait(timeout=5)
                except (OSError, subprocess.TimeoutExpired):
                    if process.poll() is None:
                        print(f"未能停止 {name}（PID {process.pid}）。", file=sys.stderr)


class LocalMySQL:
    def __init__(self, env):
        mysql_bin = Path("C:/Program Files/MySQL/MySQL Server 8.0/bin")
        server = executable("mysqld.exe", "ZHIPING_MYSQLD_EXE", [mysql_bin / "mysqld.exe"],
                            "请安装 MySQL Server 8.0")
        self.client = str(Path(server).with_name("mysql.exe"))
        if not Path(self.client).is_file():
            raise RuntimeError("找不到与 mysqld.exe 同目录的 mysql.exe。")
        self.data = PLUS / "mysql"
        self.credentials = PLUS / "mysql-credentials.json"
        self.env = env | {"MYSQL_TEST_LOGIN_FILE": str(PLUS / ".mysql-empty-login-path")}
        self.command = [
            server, "--no-defaults", "--console", f"--basedir={Path(server).parent.parent}",
            f"--datadir={self.data}", f"--bind-address={HOST}", f"--port={MYSQL_PORT}",
            "--mysqlx=OFF", "--innodb-buffer-pool-size=128M", "--persisted-globals-load=OFF",
            "--general-log=OFF", "--slow-query-log=OFF", "--skip-log-bin",
            "--local-infile=OFF", "--secure-file-priv=NULL",
        ]
        self.url = f"jdbc:mysql://{HOST}:{MYSQL_PORT}/zhiping"
        self.passwords = self.prepare()

    def prepare(self):
        if self.data.is_symlink() or self.data.resolve() != self.data:
            raise RuntimeError("MySQL 数据目录必须位于项目自己的 .local/plus/mysql。")
        if self.credentials.resolve() != self.credentials:
            raise RuntimeError("MySQL 凭据必须位于项目自己的 .local/plus。")
        if self.data.exists():
            if not (self.data / "mysql").is_dir() or not self.credentials.is_file():
                raise RuntimeError("本机 MySQL 数据目录或凭据不完整，请检查 .local/plus/mysql。")
        if self.credentials.is_file():
            try:
                passwords = json.loads(self.credentials.read_text(encoding="ascii"))
                for name in ("root", "app", "analytics"):
                    if not re.fullmatch(r"[A-Za-z0-9_-]{43}", passwords[name]):
                        raise ValueError
                if not isinstance(passwords.get("bootstrap"), bool):
                    raise ValueError
            except (KeyError, TypeError, ValueError) as error:
                raise RuntimeError("本机 MySQL 凭据无法读取，请检查 .local/plus/mysql-credentials.json。") from error
        else:
            passwords = {name: secrets.token_urlsafe(32) for name in ("root", "app", "analytics")}
            passwords["bootstrap"] = True
            with self.credentials.open("x", encoding="ascii") as output:
                json.dump(passwords, output)
        if not self.data.exists():
            self.data.mkdir()
            with (PLUS_LOGS / "mysql-init.log").open("ab") as log:
                result = subprocess.run(
                    [*self.command, "--initialize-insecure"], cwd=BASE, env=self.env,
                    stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT, timeout=180,
                )
            if result.returncode:
                raise RuntimeError("MySQL 初始化失败，请查看 .local/plus/logs/mysql-init.log。")
        return passwords

    def sql(self, query, password):
        return subprocess.run(
            [self.client, "--no-defaults", "--protocol=TCP", f"--host={HOST}", f"--port={MYSQL_PORT}",
             "--user=root", "--batch", "--skip-column-names", "--connect-timeout=2"],
            cwd=BASE, env=self.env | {"MYSQL_PWD": password}, input=query, text=True,
            capture_output=True, timeout=8,
        )

    def owns_connection(self, password):
        result = self.sql("SELECT @@datadir, @@port;\n", password)
        if result.returncode:
            return False
        location, port = result.stdout.strip().split("\t")
        if Path(location).resolve() != self.data or port != str(MYSQL_PORT):
            raise RuntimeError("MySQL 返回了其它实例的数据目录，已停止全量启动。")
        return True

    def initialize_accounts(self):
        root = self.passwords["root"]
        if not self.owns_connection(root):
            if not self.passwords["bootstrap"] or not self.owns_connection(""):
                return False
            root = ""
        app = self.passwords["app"]
        result = self.sql(
            "CREATE DATABASE IF NOT EXISTS zhiping CHARACTER SET utf8mb4;\n"
            f"CREATE USER IF NOT EXISTS 'zhiping_app'@'{HOST}' IDENTIFIED BY '{app}';\n"
            f"GRANT ALL PRIVILEGES ON zhiping.* TO 'zhiping_app'@'{HOST}';\n"
            + (f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{self.passwords['root']}';\n" if not root else ""),
            root,
        )
        if result.returncode:
            raise RuntimeError("初始化本机 MySQL 业务账号失败。")
        if self.passwords["bootstrap"]:
            self.passwords["bootstrap"] = False
            temp = self.credentials.with_suffix(".tmp")
            temp.write_text(json.dumps(self.passwords), encoding="ascii")
            temp.replace(self.credentials)
        return True

    def grant_analytics(self):
        principal = f"'zhiping_analytics'@'{HOST}'"
        password = self.passwords["analytics"]
        grants = (
            ("accounts", "created_at"),
            ("companies", "id,status,created_at"),
            ("jobs", "id,company_id,status,created_at"),
            ("applications", "id,job_id,status,applied_at"),
            ("interviews", "application_id,status,starts_at"),
        )
        create = f"CREATE USER IF NOT EXISTS {principal} IDENTIFIED BY '{password}';\n"
        grant = "".join(f"GRANT SELECT ({columns}) ON zhiping.{table} TO {principal};\n"
                        for table, columns in grants)
        if self.sql(create + grant, self.passwords["root"]).returncode:
            raise RuntimeError("配置 MySQL 统计账号的读取权限失败。")

    def app_environment(self, username, password):
        return {
            "ZHIPING_MYSQL_URL": self.url,
            "ZHIPING_MYSQL_USER": username,
            "ZHIPING_MYSQL_PASSWORD": self.passwords[password],
        }

    def stop(self):
        for password in (self.passwords["root"], "") if self.passwords["bootstrap"] else (self.passwords["root"],):
            if self.owns_connection(password):
                self.sql("SHUTDOWN;\n", password)
                return


def http_ready(url):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    request = urllib.request.Request(url, headers={"X-Zhiping-Request": "web"})
    with opener.open(request, timeout=3) as response:
        return response.status == 200


def main():
    parser = argparse.ArgumentParser(description="启动智聘云图 Windows 本机增强版。")
    parser.add_argument("--no-browser", action="store_true", help="启动后不自动打开浏览器。")
    parser.add_argument("--mysql", action="store_true", help="启用独立 MySQL 和统计服务。")
    args = parser.parse_args()
    if sys.platform != "win32":
        raise RuntimeError("此启动器用于 Windows。")
    if sys.version_info < (3, 11):
        raise RuntimeError("需要 Python 3.11 或更高版本。")

    java = shutil.which("java")
    if not java:
        raise RuntimeError("需要 Java 21，请把 Java 的 bin 目录加入 PATH。")
    redis = executable("redis-server.exe", "ZHIPING_REDIS_EXE",
                       [RELEASE / "redis" / "redis-server.exe", Path("D:/redis/redis-server.exe")],
                       "请安装 Windows 版 Redis")
    mongo_home = Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "MongoDB" / "Server"
    mongo = executable("mongod.exe", "ZHIPING_MONGOD_EXE",
                       [RELEASE / "mongodb" / "mongod.exe",
                        *sorted(mongo_home.glob("*/bin/mongod.exe"), reverse=True)],
                       "请安装 MongoDB Community Server")
    server = jar("server", "zhiping")
    gateway = jar("gateway", "gateway")
    analytics = jar("analytics", "analytics-service") if args.mysql else None
    check_ports(args.mysql)

    redis_data = PLUS / ("redis-full" if args.mysql else "redis")
    mongo_data = PLUS / ("mongo-full" if args.mysql else "mongo")
    db = PLUS / "db" / "zhiping"
    for path in (PLUS_LOGS, redis_data, mongo_data, db.parent):
        path.mkdir(parents=True, exist_ok=True)

    password = secrets.token_urlsafe(32)
    services = Services(child_environment())
    title = "全量版" if args.mysql else "增强版"
    print(f"正在启动智聘云图本机{title}… 日志位于 .local/plus/logs。", flush=True)
    mysql = LocalMySQL(services.env) if args.mysql else None
    analytics_token = secrets.token_urlsafe(32)
    service_token = secrets.token_urlsafe(32)
    with TemporaryDirectory(prefix="redis-", dir=PLUS) as config_dir:
        config = Path(config_dir) / "redis.conf"
        config.write_text(
            f"bind {HOST}\nport {REDIS_PORT}\nprotected-mode yes\n"
            f"requirepass {password}\ndir .\nappendonly yes\nappendfsync everysec\n",
            encoding="ascii",
        )
        try:
            services.launch("redis", [redis, str(config)], cwd=redis_data)
            services.launch("mongo", [mongo, "--bind_ip", HOST, "--port", str(MONGO_PORT),
                                      "--dbpath", str(mongo_data), "--wiredTigerCacheSizeGB", "0.25"])
            if mysql:
                services.launch("mysql", mysql.command)
            services.wait(
                lambda: redis_command(password, "PING") == b"+PONG\r\n" and listening(MONGO_PORT),
                "Redis、MongoDB", timeout=45,
            )
            server_env = {
                "SPRING_PROFILES_ACTIVE": "redis",
                "SPRING_DATASOURCE_URL": f"jdbc:h2:file:{db.as_posix()};MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "SPRING_DATA_REDIS_HOST": HOST,
                "SPRING_DATA_REDIS_PORT": str(REDIS_PORT),
                "SPRING_DATA_REDIS_PASSWORD": password,
                "SPRING_DATA_REDIS_DATABASE": "1" if mysql else "0",
                "ZHIPING_SERVICE_TOKEN": service_token,
            }
            if mysql:
                services.wait(mysql.initialize_accounts, "MySQL", timeout=60)
                del server_env["SPRING_DATASOURCE_URL"]
                server_env.update(mysql.app_environment("zhiping_app", "app"))
                server_env.update(
                    SPRING_PROFILES_ACTIVE="mysql,redis",
                    SERVER_SERVLET_SESSION_COOKIE_NAME="ZHIPING_FULL_SESSION",
                    ZHIPING_ANALYTICS_URL=f"http://{HOST}:{ANALYTICS_PORT}",
                    ZHIPING_ANALYTICS_TOKEN=analytics_token,
                )
            services.launch("server", [java, "-Xmx384m", "-jar", str(server)], overrides=server_env)
            services.launch("ai", [sys.executable, "-m", "uvicorn", "service:app", "--app-dir", "ai",
                                   "--host", HOST, "--port", "8091", "--no-access-log"], overrides={
                "PYTHONPATH": os.pathsep.join(map(str, (RELEASE / "python", LOGS / "python", BASE / "ai"))),
                "ZHIPING_MONGO_URI": f"mongodb://{HOST}:{MONGO_PORT}/{'zhiping_full' if mysql else 'zhiping'}",
                "ZHIPING_DEEPSEEK": "0",
                "ZHIPING_SERVICE_TOKEN": service_token,
            })
            services.launch("gateway", [java, "-Xmx256m", "-jar", str(gateway)])
            services.wait(
                lambda: http_ready(f"http://{HOST}:8091/health") and http_ready(URL + "api/jobs"),
                "智聘云图", timeout=120,
            )
            if mysql:
                mysql.grant_analytics()
                analytics_env = mysql.app_environment("zhiping_analytics", "analytics")
                analytics_env.update(SERVER_PORT=str(ANALYTICS_PORT), SERVER_ADDRESS=HOST,
                                     ZHIPING_ANALYTICS_TOKEN=analytics_token)
                services.launch("analytics", [java, "-Xmx256m", "-jar", str(analytics)], overrides=analytics_env)
                services.wait(lambda: http_ready(f"http://{HOST}:{ANALYTICS_PORT}/health"), "统计服务", timeout=60)
            print(f"已启动 {URL}   按 Ctrl+C 停止服务。", flush=True)
            if not args.no_browser:
                webbrowser.open(URL)
            while True:
                services.check()
                time.sleep(1)
        finally:
            services.stop(password, mysql)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("已停止。", flush=True)
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
