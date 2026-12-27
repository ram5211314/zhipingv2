"""Verify committed job changes survive immediate shutdown in a disposable Windows H2 demo."""

import argparse
import os
from pathlib import Path
import runpy
import secrets
import shutil
import sys
from tempfile import TemporaryDirectory
from unittest.mock import patch


class StopDemo(Exception):
    """Leave the startup loop through the launcher's normal cleanup path."""


def verify(directory, plus):
    tests = Path(__file__).resolve().parent
    api = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    call, login = api["call"], api["login"]
    marker = "restart" + secrets.token_hex(6)
    job_id = None
    verified = False

    def check(_url):
        nonlocal job_id, verified
        recruiter = login("qinghe.hr")
        if job_id is None:
            admin = login("admin")
            company = call(recruiter, "/session")["user"]["companyId"]
            job_id = search["publish"](recruiter, marker)
            search["approve"](admin, job_id)
            assert call(api["client"](), f"/jobs/{job_id}")["title"] == marker
            search["set_company_status"](admin, company, "DISABLED")
            search["set_company_status"](admin, company, "ACTIVE")
            recruiter = login("qinghe.hr")
            assert call(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})["ok"]
            # Quit immediately after a successful response. A delay here can hide a lost write.
            raise StopDemo()

        jobs = call(recruiter, "/recruiter/jobs")
        assert next(row["status"] for row in jobs if row["id"] == job_id) == "CLOSED"
        guest = api["client"]()
        call(guest, f"/jobs/{job_id}", expected=404)
        assert call(guest, "/jobs/search?q=" + marker)["items"] == []
        verified = True
        raise StopDemo()

    launcher = directory / ("start_plus.py" if plus else "start.py")
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(("ZHIPING_", "SPRING_", "DEEPSEEK_", "SERVER_", "WEB_PORT"))}
    with patch.dict(os.environ, env, clear=True), patch("webbrowser.open", check), \
            patch.object(sys, "path", [str(directory), *sys.path]), patch.object(sys, "argv", [str(launcher)]):
        for _ in range(2):
            try:
                runpy.run_path(str(launcher), run_name="__main__")
            except StopDemo:
                continue
            raise AssertionError("Launcher exited before the test ran")
    assert verified
    print("PASS company active and closed job retained after immediate Windows H2 restart")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path, help="extracted Windows package")
    parser.add_argument("--plus", action="store_true", help="exercise the Redis and MongoDB H2 launcher")
    args = parser.parse_args()
    if sys.platform != "win32":
        parser.error("requires Windows")
    with TemporaryDirectory(prefix="zhiping-restart-") as temp:
        directory = Path(temp)
        for script in ("start.py", "start_plus.py"):
            shutil.copyfile(args.package / script, directory / script)
        for folder in ("ai", "runtime"):
            shutil.copytree(args.package / folder, directory / folder)
        verify(directory, args.plus)
