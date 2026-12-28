"""Check PC and mobile resume recommendations against a disposable Windows build."""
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
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="msedge")
        for width, route in ((1440, "jobs"), (360, "resume")):
            page = browser.new_page(viewport={"width": width, "height": 900 if width > 760 else 800},
                                    is_mobile=width < 760, has_touch=width < 760)
            page.set_default_timeout(12000)
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            test = page.get_by_test_id
            entry = test("resume-recommendations-open")
            dialog = test("resume-recommendations")
            report = test("recommendation-report")
            jobs = test("recommendation-job")

            def login(name):
                r = page.context.request.post(url + "api/session", headers={"X-Zhiping-Request": "web"},
                                              data={"username": name, "password": "demo-zhire"})
                assert r.ok

            def capture(label):
                assert page.evaluate("document.documentElement.scrollWidth <= innerWidth + 1")
                if dialog.is_visible():
                    assert dialog.evaluate("d => d.scrollWidth <= d.clientWidth + 1")
                    assert dialog.locator(".c-recommend-body").evaluate("e => e.scrollWidth <= e.clientWidth + 1")
                if args.screenshots:
                    page.screenshot(path=args.screenshots / f"recommend-{label}-{width}.png")

            login("candidate")
            page.goto(url + "#/" + route)
            entry.wait_for()
            capture("entry")
            entry.click()
            report.wait_for()
            expect(test("recommendation-generate")).to_have_count(0)
            assert 2 <= jobs.count() <= 3
            expect(report).to_contain_text("本地规则核对")
            capture("report")
            jobs.nth(1).click()
            expect(jobs.nth(1)).to_have_attribute("aria-pressed", "true")
            jobs.first.click()
            citation = test("recommendation-citation").first
            line = int(citation.locator("span").inner_text().split()[1])
            quote = citation.locator("q").inner_text()
            citation.click()
            selected = dialog.locator('[data-testid="recommendation-resume-line"][aria-current=true]')
            expect(selected).to_have_attribute("data-line", str(line))
            expect(selected).to_contain_text(quote)
            capture("citation")
            test("recommendation-edit").click()
            editor = page.get_by_role("textbox", name="简历内容")
            before = editor.input_value()
            updated = before + "\n使用 React 完成虚构组件交互测试 " + str(width)
            editor.fill(updated)
            with page.expect_response(lambda r: r.url.endswith("/api/ai/recommendations")) as saved:
                page.get_by_role("button", name="确认保存").click()
            response = saved.value.json()
            assert saved.value.ok and response["items"]
            report.wait_for()
            expect(dialog).to_contain_text("简历版本 " + str(response["version"]))
            request = page.context.request
            r = request.put(url + "api/resume", headers={"X-Zhiping-Request": "web"},
                            data={"content": before, "version": response["version"]})
            assert r.ok
            page.evaluate("window.dispatchEvent(new Event('focus'))")
            expect(dialog).to_contain_text("原报告已清除")
            expect(report).to_have_count(0)
            expect(test("recommendation-citation")).to_have_count(0)
            capture("expired")
            test("recommendation-retry").click()
            report.wait_for()
            test("recommendation-details").click()
            page.wait_for_url("**/#/job/*")
            expect(dialog).to_have_count(0)
            page.goto(url + "#/" + route)
            entry.click()
            report.wait_for()
            login("demo.jiaqing")
            with page.expect_navigation(wait_until="domcontentloaded"):
                page.evaluate("window.dispatchEvent(new Event('focus'))")
            expect(dialog).to_have_count(0)
            expect(test("recommendation-resume-line")).to_have_count(0)
            assert not errors, errors
            print("PASS", width, route, "recommendations, evidence, edit, expiry, details and account change", flush=True)
            page.close()
        browser.close()
    raise Complete()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path, help="extracted Windows package")
    parser.add_argument("--screenshots", type=Path, help="existing output directory")
    args = parser.parse_args()
    if sys.platform != "win32":
        parser.error("requires Windows")
    with TemporaryDirectory(prefix="zhiping-recommend-") as temp:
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
