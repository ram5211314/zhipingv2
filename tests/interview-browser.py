"""Check PC and mobile interview sessions against a disposable Windows build."""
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
    job = helpers["publish"](recruiter, "前端开发工程师", skills="Vue,TypeScript",
                             requirements="关注页面性能与交付质量。")
    helpers["approve"](admin, job)
    version = api(owner, "/resume")["version"]
    application = api(owner, f"/jobs/{job}/applications", {"version": version})["id"]

    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="msedge")
        desktop = browser.new_page(viewport={"width": 1440, "height": 900})
        phone = browser.new_page(viewport={"width": 360, "height": 800}, is_mobile=True, has_touch=True)

        def sign_in(page, name="candidate"):
            r = page.context.request.post(url + "api/session", headers={"X-Zhiping-Request": "web"},
                                          data={"username": name, "password": "demo-zhire"})
            assert r.ok

        def open_panel(page):
            row = page.locator(f"#application-{application}")
            row.locator(".c-application-toggle").wait_for()
            if row.locator(".c-application-toggle").get_attribute("aria-expanded") != "true":
                row.locator(".c-application-toggle").click()
            row.get_by_role("button", name="模拟面试").click()
            page.locator(".zh-interview-job").wait_for()

        def submit(page, text, count):
            page.locator("#zh-interview-answer").fill(text)
            page.locator(".zh-interview-compose button[type=submit]").click()
            expect(page.locator(".zh-interview-history details")).to_have_count(count)
            expect(page.locator(".zh-interview-compose button[type=submit]:enabled")).to_have_count(0)

        def capture(page, name):
            panel = page.locator("dialog.zh-interview")
            assert panel.evaluate("e => e.scrollWidth <= e.clientWidth && e.getBoundingClientRect().x >= 0")
            body = panel.locator(".zh-interview-body")
            assert body.evaluate("e => e.scrollWidth <= e.clientWidth")
            if args.screenshots:
                body.evaluate("e => e.scrollTop = 0")
                page.screenshot(path=args.screenshots / (name + ".png"))

        for page in (desktop, phone):
            page.set_default_timeout(8500)
            sign_in(page)
            page.goto(url + "#/applications")
            open_panel(page)
        capture(desktop, "interview-pc")
        capture(phone, "interview-mobile")
        submit(desktop, "我参与过开发。", 1)
        submit(phone, "不同窗口不能覆盖已经保存的回答。", 1)
        expect(phone.locator(".zh-interview-notice")).to_be_visible()
        expect(phone.locator(".zh-interview-followup")).to_be_visible()
        phone.get_by_role("button", name="稍后继续").click()
        phone.reload()
        open_panel(phone)
        expect(phone.locator(".zh-interview-followup")).to_be_visible()
        capture(phone, "interview-follow")
        submit(phone, "在校园报名系统项目中，我负责实现报名表单校验。", 2)
        submit(phone, "我对比了两种组件库，因为团队已有组件更容易维护。", 3)
        expect(phone.locator(".zh-interview-followup")).to_be_visible()
        submit(phone, "我比较了自研组件库和开源组件库。", 4)
        submit(phone, "我测试了移动端报名页面。", 5)
        expect(phone.locator(".zh-interview-followup")).to_be_visible()
        submit(phone, "暂时没有记录具体变化。", 6)
        expect(phone.locator(".zh-interview-report")).to_be_visible()
        capture(phone, "interview-report-mobile")
        desktop.reload()
        open_panel(desktop)
        expect(desktop.locator(".zh-interview-report")).to_be_visible()
        capture(desktop, "interview-report")
        desktop.get_by_role("button", name="再练一次").click()
        desktop.get_by_role("button", name="取消", exact=True).click()
        expect(desktop.locator(".zh-interview-report")).to_be_visible()
        desktop.get_by_role("button", name="再练一次").click()
        desktop.get_by_role("button", name="确认重新开始").click()
        desktop.locator("#zh-interview-answer").fill("虚构私人草稿")
        expect(desktop.locator(".zh-interview-history")).to_have_count(0)
        for page in (desktop, phone):
            sign_in(page, "demo.jiaqing")
            with page.expect_navigation(wait_until="domcontentloaded"):
                page.evaluate("window.dispatchEvent(new Event('focus'))")
            expect(page.locator("dialog.zh-interview")).to_have_count(0)
            expect(page.locator(f"#application-{application}")).to_have_count(0)
        browser.close()
    print("PASS PC/H5 follow-up, competing answers, refresh, report, confirmed restart and account change")
    raise Complete()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path, help="extracted Windows package")
    parser.add_argument("--screenshots", type=Path, help="existing output directory")
    args = parser.parse_args()
    if sys.platform != "win32":
        parser.error("requires Windows")
    with TemporaryDirectory(prefix="zhiping-interview-") as temp:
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
