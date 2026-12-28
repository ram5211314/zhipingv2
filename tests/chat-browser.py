"""Exercise account replacement in an isolated Windows package with Playwright and Edge."""
import argparse
import os
from pathlib import Path
import runpy
import shutil
import sys
from tempfile import TemporaryDirectory
from unittest.mock import patch

from playwright.sync_api import expect, sync_playwright


class Complete(Exception):
    pass


def check(url):
    helpers = runpy.run_path(str(Path(__file__).with_name("search-smoke.py")))
    login, api = helpers["login"], helpers["api"]
    recruiter, _ = login("qinghe.hr", "RECRUITER")
    admin, _ = login("admin", "ADMIN")
    owner, _ = login("candidate", "CANDIDATE")
    job = helpers["publish"](recruiter, "前端性能工程师", skills="JavaScript,Vue")
    helpers["approve"](admin, job)
    version = api(owner, "/resume")["version"]
    application = api(owner, f"/jobs/{job}/applications", {"version": version})["id"]

    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="msedge")
        context = browser.new_context(viewport={"width": 390, "height": 844}, is_mobile=True, has_touch=True)
        page = context.new_page()
        page.set_default_timeout(8000)
        entry = page.locator(".c-assistant-entry")
        field = page.locator(".zh-chat-input textarea")

        def login_in_shared_session(username):
            response = context.request.post(url + "api/session", headers={"X-Zhiping-Request": "web"},
                                            data={"username": username, "password": "demo-zhire"})
            assert response.ok

        def ask(question):
            field.fill(question)
            with page.expect_response(lambda r: r.url.endswith("/api/ai/chat")) as reply:
                page.locator(".zh-chat-input button").click()
            assert reply.value.ok
            return reply.value.json()["citations"]

        def focus():
            page.evaluate("window.dispatchEvent(new Event('focus'))")

        def replace_session(username):
            field.fill("虚构草稿")
            login_in_shared_session(username)
            with page.expect_navigation(wait_until="domcontentloaded"):
                focus()
            entry.click()
            expect(page.locator(".zh-chat-exchange,.zh-chat-context")).to_have_count(0)
            expect(field).to_have_value("")

        login_in_shared_session("candidate")
        page.goto(url + "#/messages")
        entry.click()
        first = ask("青禾科技的投递进度")[0]
        assert first["id"] == application and "已投递" in first["quote"]
        page.locator(".zh-chat-follow").first.click()
        page.locator(".zh-chat-context").wait_for()
        api(recruiter, f"/recruiter/applications/{application}", {"status": "VIEWED"}, "PATCH")
        focus()
        page.locator(".zh-chat-expired").wait_for()
        expect(page.locator(".zh-chat-context,.zh-chat-answer")).to_have_count(0)
        current = ask("我的投递进度")[0]
        assert current["id"] == application and "已查看" in current["quote"]
        assert ask("杭州有哪些前端岗位？")[0]["id"] == job
        api(recruiter, "/actions/jobStatus", {"id": job, "status": "CLOSED"})
        focus()
        expect(page.locator(".zh-chat-expired")).to_have_count(2)
        expect(page.locator(".zh-chat-answer")).to_have_count(1)
        page.locator(".zh-chat-follow").first.click()
        replace_session("demo.jiaqing")
        assert not ask("天气如何")
        expect(page.locator(".zh-chat-answer")).to_have_count(1)
        replace_session("candidate")
        browser.close()
    print("PASS live stage updates, job closure and account replacement with and without citations")
    raise Complete()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path, help="extracted Windows package")
    args = parser.parse_args()
    if sys.platform != "win32":
        parser.error("requires Windows")
    with TemporaryDirectory(prefix="zhiping-chat-") as temp:
        directory = Path(temp)
        shutil.copyfile(args.package / "start.py", directory / "start.py")
        for name in ("ai", "runtime"):
            shutil.copytree(args.package / name, directory / name)
        env = {k: v for k, v in os.environ.items()
               if not k.upper().startswith(("ZHIPING_", "SPRING_", "SERVER_", "DEEPSEEK_", "WEB_PORT"))}
        with patch.dict(os.environ, env, clear=True), patch("webbrowser.open", check):
            try:
                runpy.run_path(str(directory / "start.py"), run_name="__main__")
            except Complete:
                pass
            else:
                raise AssertionError("Browser checks did not run")
