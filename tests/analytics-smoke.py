"""Exercise the standalone analytics jar against a disposable MySQL instance."""

import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


ROOT = Path(__file__).resolve().parents[1]
DATA = """
create database analytics_fixture;
use analytics_fixture;
create table accounts (created_at datetime, private_note varchar(40));
create table companies (id int primary key, created_at datetime, status varchar(20));
create table jobs (id int primary key, company_id int, created_at datetime, status varchar(20));
create table applications (id int primary key, job_id int, applied_at timestamp, status varchar(20), resume_snapshot varchar(40));
create table interviews (application_id int, starts_at timestamp, status varchar(20), place varchar(40));
insert into accounts values ('2026-12-20 00:00:00', 'fictional'), ('2026-11-20 00:00:00', 'fictional');
insert into companies values (1, '2026-12-21 23:59:59', 'ACTIVE'), (2, '2026-12-20 00:00:00', 'DISABLED'),
                             (3, '2026-11-20 00:00:00', 'ACTIVE');
insert into jobs values (10, 1, '2026-12-20 00:00:00', 'OPEN'), (11, 1, '2026-12-21 00:00:00', 'CLOSED'),
                        (20, 2, '2026-12-21 00:00:00', 'OPEN'),
                        (30, 3, '2026-12-22 00:00:00', 'OPEN'), (31, 3, '2026-11-20 00:00:00', 'OPEN');
insert into applications values (100, 10, '2026-12-21 23:59:59', 'SUBMITTED', 'fictional'),
                                (101, 11, '2026-12-22 00:00:00', 'VIEWED', 'fictional'),
                                (102, 10, '2026-12-22 23:59:59', 'INTERVIEW', 'fictional'),
                                (103, 10, '2026-12-23 00:00:00', 'VIEWED', 'fictional'),
                                (104, 30, '2026-12-22 12:00:00', 'SUBMITTED', 'fictional'),
                                (105, 31, '2026-11-20 00:00:00', 'SUBMITTED', 'fictional');
insert into interviews values (100, '2026-12-21 23:59:59', 'SCHEDULED', 'fictional'),
                              (101, '2026-12-22 00:00:00', 'SCHEDULED', 'fictional'),
                              (102, '2026-12-22 23:59:59', 'SCHEDULED', 'fictional'),
                              (102, '2026-12-22 12:00:00', 'CANCELLED', 'fictional'),
                              (103, '2026-12-23 00:00:00', 'SCHEDULED', 'fictional'),
                              (104, '2026-12-22 12:00:00', 'SCHEDULED', 'fictional');
create user 'fixture_reader'@'127.0.0.1' identified by 'fixture-reader-password';
grant select (created_at) on analytics_fixture.accounts to 'fixture_reader'@'127.0.0.1';
grant select (id, created_at, status) on analytics_fixture.companies to 'fixture_reader'@'127.0.0.1';
grant select (id, company_id, created_at, status) on analytics_fixture.jobs to 'fixture_reader'@'127.0.0.1';
grant select (id, job_id, status, applied_at) on analytics_fixture.applications to 'fixture_reader'@'127.0.0.1';
grant select (application_id, status, starts_at) on analytics_fixture.interviews to 'fixture_reader'@'127.0.0.1';
"""


def listen_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def await_start(check, process, name):
    for _ in range(100):
        if process.poll() is not None:
            raise RuntimeError(f"{name} exited with code {process.returncode}")
        try:
            if check():
                return
        except (OSError, URLError):
            pass
        time.sleep(0.25)
    raise RuntimeError(f"{name} never reached readiness")


@contextlib.contextmanager
def background(command, log, shutdown=None, **options):
    with log.open("wb") as output:
        process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT, **options)
        try:
            yield process
        except Exception:
            print(log.read_text(encoding="utf-8", errors="replace"))
            raise
        finally:
            if shutdown and process.poll() is None:
                subprocess.run(shutdown, capture_output=True, timeout=10)
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    pass
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


def check_http(port, token):
    base = f"http://127.0.0.1:{port}/internal/analytics/"
    query = dict(start="2026-12-20", end="2026-12-21", allTime="false", users="true", companies="true", jobs="true")

    def get(path, params, auth):
        headers = {} if auth is None else {"Authorization": f"Bearer {auth}"}
        request = Request(base + path + "?" + urlencode(params), headers=headers)
        try:
            with urlopen(request, timeout=5) as response:
                assert response.headers["Cache-Control"] == "no-store"
                return json.load(response)
        except HTTPError as error:
            return error.code

    def stats(auth=token, **values):
        return get("stats", query | values, auth)

    def recruiter(company_id=1, day="2026-12-22", auth=token):
        return get("recruiter", {"companyId": company_id, "day": day}, auth)

    assert stats(auth=None) == 401
    assert stats(auth="invalid-fixture-token") == 401
    assert stats(start="2026-12-22") == 400
    assert stats(start="2020-01-01") == 400
    assert stats(start="2026-02-30") == 400
    expected = {
        "users": 1, "companies": 1, "jobs": 1, "applications": 1,
        "trend": [
            {"date": "2026-12-20", "users": 1, "companies": 0, "jobs": 1, "applications": 0, "count": 0},
            {"date": "2026-12-21", "users": 0, "companies": 1, "jobs": 0, "applications": 1, "count": 1},
        ],
    }
    assert stats() == expected
    assert stats(allTime="true") == expected | {"users": 2, "companies": 2, "jobs": 3, "applications": 6}
    empty = {"users": 0, "companies": 0, "jobs": 0, "applications": 0}
    assert stats(users="false", companies="false", jobs="false") == empty | {
        "trend": [empty | {"date": "2026-12-20", "count": 0}, empty | {"date": "2026-12-21", "count": 0}],
    }

    assert recruiter(auth=None) == 401
    assert recruiter(auth="invalid-fixture-token") == 401
    assert recruiter(company_id=0) == 400
    assert recruiter(day="2026-02-30") == 400
    assert get("recruiter", {"day": "2026-12-22"}, token) == 400
    company_one = {"openJobs": 1, "newApplications": 2, "pendingApplications": 1, "todayInterviews": 2}
    assert recruiter() == company_one
    assert recruiter(day="2026-12-21") == company_one | {"newApplications": 1, "todayInterviews": 1}
    assert recruiter(day="2026-12-23") == company_one | {"newApplications": 1, "todayInterviews": 1}
    assert recruiter(company_id=3) == {"openJobs": 2, "newApplications": 1, "pendingApplications": 2, "todayInterviews": 1}
    assert recruiter(company_id=999) == {"openJobs": 0, "newApplications": 0, "pendingApplications": 0, "todayInterviews": 0}


def check_reader(client):
    requests = (
        ("select private_note from accounts", 1143),
        ("select resume_snapshot from applications", 1143),
        ("select place from interviews", 1143),
        ("delete from applications where id=0", 1142),
    )
    for statement, error_code in requests:
        result = subprocess.run(
            client + ["--user=fixture_reader", "--database=analytics_fixture", "-e", statement],
            env=os.environ | {"MYSQL_PWD": "fixture-reader-password"}, capture_output=True, text=True, timeout=5,
        )
        assert result.returncode != 0 and f"ERROR {error_code} " in result.stderr, result.stderr


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--mysql-bin", type=Path, required=True)
    args.add_argument("--java", default="java")
    args.add_argument("--jar", type=Path, default=ROOT / "analytics/target/analytics-service-0.1.0-SNAPSHOT.jar")
    options = args.parse_args()
    suffix = ".exe" if os.name == "nt" else ""
    mysqld = str(options.mysql_bin / ("mysqld" + suffix))
    mysql = str(options.mysql_bin / ("mysql" + suffix))
    local = ROOT / ".local"
    local.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="analytics-test-", dir=local) as scratch:
        work = Path(scratch)
        data = "--datadir=" + str(work / "db")
        subprocess.run([mysqld, "--no-defaults", "--initialize-insecure", "--console", data], check=True, timeout=45)
        db_port, service_port = listen_port(), listen_port()
        db = [mysqld, "--no-defaults", "--console", "--mysqlx=OFF", "--bind-address=127.0.0.1",
              f"--port={db_port}", data, f"--socket={work / 'mysql.sock'}"]
        client_options = [mysql, "--no-defaults", "--host=127.0.0.1", f"--port={db_port}", "--protocol=tcp"]
        client = client_options + ["--user=root"]
        with background(db, work / "mysql.log", shutdown=client + ["-e", "shutdown"]) as database:
            await_start(lambda: subprocess.run(client + ["-e", "select 1"], capture_output=True, timeout=5).returncode == 0,
                        database, "MySQL")
            subprocess.run(client, input=DATA, text=True, check=True, timeout=10)
            check_reader(client_options)
            token = secrets.token_urlsafe(32)
            environ = os.environ | {
                "ZHIPING_ANALYTICS_TOKEN": token,
                "ZHIPING_MYSQL_URL": f"jdbc:mysql://127.0.0.1:{db_port}/analytics_fixture?allowPublicKeyRetrieval=true&sslMode=DISABLED",
                "ZHIPING_MYSQL_USER": "fixture_reader", "ZHIPING_MYSQL_PASSWORD": "fixture-reader-password",
                "SERVER_ADDRESS": "127.0.0.1", "SERVER_PORT": str(service_port),
            }
            with background([options.java, "-jar", str(options.jar)], work / "analytics.log", env=environ) as service:
                def ready():
                    with urlopen(f"http://127.0.0.1:{service_port}/health", timeout=5) as response:
                        return json.load(response) == {"status": "UP"}

                await_start(ready, service, "analytics-service")
                check_http(service_port, token)
    print("Analytics MySQL smoke test passed")


if __name__ == "__main__":
    main()
