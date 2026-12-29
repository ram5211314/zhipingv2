"""Run with python tests/report_test.py."""

from io import BytesIO
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from deploy import report


def log_event(now, number=1, **changes):
    event = {
        "ts": now, "id": f"00000000-0000-4000-8000-{number:012x}", "service": "gateway",
        "kind": "in", "method": "GET", "route": "/private-account", "status": 200,
        "ms": 15, "peer": "-", "reason": "ok",
    }
    event.update(changes)
    return b"ZP_HTTP " + json.dumps(event).encode("utf-8") + b"\n"


class HtmlReportTests(unittest.TestCase):
    def test_cli_publishes_local_utf8_report_without_docker_or_private_fields(self):
        now = time.time_ns() // 1_000_000 - 200
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "fixture.log").write_bytes(
                log_event(now, ms=800, route="/api/jobs/{id}")
                + log_event(now + 17, service="server", kind="out", peer="jobs", status=503)
                + log_event(now - 15, 2, ms=45)
                + b"raw https://local.invalid/?email=account@example.invalid <script>alert(99)</script>\n"
            )
            output = root / "报告" / "智聘云图.html"
            with patch.object(report, "collect_resources", side_effect=AssertionError("Docker resource read")), \
                    patch.object(report.LogWindow, "read_docker", side_effect=AssertionError("Docker log read")):
                self.assertEqual(report.main(["--output", str(output), "--log-dir", str(root)]), 0)
            html = output.read_text(encoding="utf-8")
        self.assertIn("最近 15 分钟 · 本地日志", html)
        self.assertIn("800 <small>ms</small>", html)
        self.assertIn("仅看错误请求", html)
        self.assertIn('data-error="1"', html)
        self.assertIn('<code class="trace-route">/api/jobs/{id}</code>', html)
        self.assertIn('<code class="trace-route">/other</code>', html)
        self.assertIn("server → jobs", html)
        self.assertIn("<td>+17 ms</td><td>server → jobs</td>", html)
        self.assertIn(">503</span>", html)
        self.assertNotIn("容器资源", html)
        for private in ("private-account", "local.invalid", "account@example.invalid", "alert(99)", "ZP_HTTP"):
            self.assertNotIn(private, html)

    def test_trace_caps_error_priority_and_gateway_requirement(self):
        now = 1_800_000_000_000
        healthy = b"".join(log_event(now - number, number, status=404 if number == 2 else 200) for number in range(2, 55))
        error = log_event(now - 200, 1, status=500)
        failure_steps = b"".join(log_event(now - 205 - n, 1, service="server", status=503) for n in range(51))
        unattached = log_event(now - 1, 1000, service="server", status=503)
        window = report.LogWindow()
        window.read(BytesIO(healthy + error + failure_steps + unattached))
        summary = window.summarize(900, now, 1000, True, False)
        html = report.render(summary)
        self.assertEqual(html.count('<details class="trace"'), 50)
        self.assertIn("显示 50 / 54 条网关请求", html)
        self.assertIn("显示 20 / 52 个事件", html)
        self.assertLess(html.index('data-error="1"'), html.index('data-error="0"'))
        self.assertLess(html.index("00000000-0000-4000-8000-000000000001"), html.index("00000000-0000-4000-8000-000000000002"))
        self.assertIn(">500</span>", html)
        self.assertNotIn("00000000-0000-4000-8000-0000000003e8", html)

    def test_resource_commands_use_only_whitelisted_project_container_ids(self):
        gateway, exited, foreign, orphan = (letter * 64 for letter in "abcd")
        compose = [
            {"ID": gateway, "Project": report.PROJECT, "Service": "gateway", "State": "running", "Health": "healthy"},
            {"ID": exited, "Project": report.PROJECT, "Service": "db", "State": "exited", "Health": "<bad>"},
            {"ID": foreign, "Project": "different", "Service": "server", "State": "running"},
            {"ID": orphan, "Project": report.PROJECT, "Service": "unrelated", "State": "running"},
        ]
        def run(command, **options):
            self.assertEqual(options["cwd"], report.ROOT)
            samples = {
                "compose": "\n".join(json.dumps(row) for row in compose),
                "inspect": f"{gateway} 2\n{exited} 1\n{foreign} 3\n",
                "stats": json.dumps({"ID": gateway[:12], "CPUPerc": "1.12%", "MemUsage": "48.3MiB / 2GiB", "MemPerc": "2.36%"}),
            }
            return subprocess.CompletedProcess(command, 0, samples[command[1]])

        with patch.object(report.subprocess, "run", side_effect=run) as docker:
            resources, note = report.collect_resources()
        commands = [call.args[0] for call in docker.call_args_list]
        self.assertEqual(commands[0], ("docker", "compose", "-p", report.PROJECT, "ps", "--all", "--format", "json"))
        self.assertEqual(commands[1][-2:], (exited, gateway))
        self.assertEqual(commands[2][-1:], (gateway,))
        self.assertEqual(note, "")
        stopped, active = resources
        self.assertEqual((stopped["service"], stopped["state"], stopped["health"], stopped["restarts"], stopped["cpu"]),
                         ("db", "已退出", "—", "1", "—"))
        self.assertEqual((active["cpu"], active["memory"], active["memory_percent"], active["restarts"]),
                         ("1.12%", "48.3MiB / 2GiB", "2.36%", "2"))

    def test_resource_failure_keeps_log_report(self):
        with patch.object(report, "docker_output", side_effect=subprocess.TimeoutExpired("docker", 20)):
            self.assertEqual(report.collect_resources(), ([], "无法读取 Compose 容器状态。"))

    def test_docker_project_selection_is_shared_between_metrics_and_logs(self):
        project = "zprestore-report-test"
        def check_log_project(_seconds):
            self.assertEqual(os.environ["COMPOSE_PROJECT_NAME"], project)

        with TemporaryDirectory() as directory, patch.dict(os.environ, {"COMPOSE_PROJECT_NAME": project}), \
                patch.object(report.LogWindow, "read_docker", side_effect=check_log_project), \
                patch.object(report, "collect_resources", return_value=([], "未找到容器。")) as collect:
            output = Path(directory) / "test.html"
            self.assertEqual(report.main(["--output", str(output)]), 0)
            self.assertIn("容器资源", output.read_text(encoding="utf-8"))
            collect.assert_called_once_with(project)


if __name__ == "__main__":
    unittest.main()
