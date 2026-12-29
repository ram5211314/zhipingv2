"""Run with python tests/observe_test.py."""

from io import BytesIO
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import MagicMock, patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from deploy import observe

NOW = 1_800_000_000_000
TRACE = "01234567-89ab-4def-8123-456789abcdef"
OTHER = "01234567-89ab-4def-8123-456789abcde0"


def event_line(**changes):
    event = {
        "ts": NOW - 10, "id": TRACE, "service": "gateway", "kind": "in",
        "method": "GET", "route": "/api/jobs/{id}", "status": 200,
        "ms": 30, "peer": "-", "reason": "ok",
    }
    event.update(changes)
    return b"gateway-1 | ZP_HTTP " + json.dumps(event).encode("ascii") + b"\n"


class ObserveTests(unittest.TestCase):
    def test_parser_rejects_unknown_fields_and_untrusted_values(self):
        self.assertEqual(observe.parse_event(event_line())["route"], "/api/jobs/{id}")
        for changes in (
            {"email": "person@example.invalid"}, {"id": TRACE.upper()}, {"ms": True},
            {"route": "/api/jobs?id=private"}, {"peer": "server"}, {"service": ["gateway"]},
            {"status": 600}, {"reason": "private"}, {"kind": "out"}, {"ts": -1},
        ):
            with self.subTest(changes=changes):
                self.assertIsNone(observe.parse_event(event_line(**changes)))
        for malformed in (
            b"arbitrary line with private material\n",
            event_line().replace(b'"ms": 30', b'"ms": 30, "ms": 40'),
            event_line().rstrip() + b" sensitive trailing data\n",
            b"ZP_HTTP " + b"[" * 2000,
            b"ZP_HTTP \xff",
        ):
            self.assertIsNone(observe.parse_event(malformed))

    def test_summarizes_window_groups_and_orders_trace(self):
        window = observe.LogWindow(TRACE)
        window.read(BytesIO(b"".join((
            event_line(ts=NOW - 1, ms=300),
            event_line(ts=NOW - 2, status=404, ms=999, reason="client"),
            event_line(ts=NOW - 3, status=500, ms=1000, reason="server"),
            event_line(ts=NOW - 4, status=200, ms=1),
            event_line(ts=NOW - 5, kind="out", peer="server", status=504, ms=1500, reason="timeout"),
            event_line(ts=NOW - 120_001), event_line(ts=NOW + 1), event_line(id=OTHER),
        ))))
        report = window.summarize(120, NOW, 1000, True, False)
        inbound, outbound = report["services"]
        self.assertEqual(inbound, {
            "service": "gateway", "kind": "in", "requests": 4, "client_errors": 1,
            "server_errors": 1, "call_failures": 0, "requests_per_second": 4 / 120,
            "error_rate": 0.5, "slow_requests": 1, "p95_ms": 1000, "max_ms": 1000,
        })
        self.assertEqual(outbound["call_failures"], 1)
        self.assertEqual([event["ts"] for event in report["events"]], list(range(NOW - 5, NOW)))
        report = window.summarize(120, NOW, 1000, True, True)
        self.assertEqual([event["status"] for event in report["events"]], [504, 500, 404])
        self.assertIn('zhiping_http_p95_seconds{service="gateway",kind="out"} 1.500',
                      observe.prometheus_report(report))

    def test_reading_skips_oversized_input_without_exposing_it(self):
        window = observe.LogWindow()
        window.read(BytesIO(b"x" * observe.MAX_LINE_BYTES + event_line() + event_line()))
        self.assertTrue(window.truncated)
        self.assertEqual(len(window.events), 1)

    def test_directory_input_merges_and_deduplicates_files(self):
        with TemporaryDirectory() as temp:
            upper = Path(temp)
            lower = upper / "extra"
            lower.mkdir()
            (upper / "server.log").write_bytes(event_line())
            (upper / "ignore.txt").write_bytes(event_line())
            (lower / "gateway.log").write_bytes(event_line(service="server"))
            window = observe.LogWindow()
            window.read_directories([upper, lower, upper])
        self.assertEqual({entry["service"] for entry in window.events}, {"gateway", "server"})
        self.assertEqual(len(window.events), 2)

    def test_docker_limits_capture_to_application_services(self):
        process = MagicMock()
        process.__enter__.return_value = process
        process.stdout = BytesIO(event_line())
        process.wait.return_value = 0
        discovered = subprocess.CompletedProcess([], 0, b"db\nserver\ngateway\nkafka\n")
        with patch.object(observe.subprocess, "run", return_value=discovered), \
                patch.object(observe.subprocess, "Popen", return_value=process) as popen:
            window = observe.LogWindow()
            window.read_docker(120)
        self.assertEqual(popen.call_args.args[0], (
            "docker", "compose", "logs", "--no-color", "--since", "120s",
            "--tail", str(observe.DOCKER_TAIL), "gateway", "server",
        ))
        self.assertEqual(len(window.events), 1)

    def test_cli_trace_errors_and_gates(self):
        now = time.time_ns() // 1_000_000
        fixture = (
            event_line(ts=now, status=404, reason="client")
            + event_line(ts=now, id=OTHER, status=503, reason="unavailable")
            + event_line(ts=now, id=OTHER, kind="out", peer="server", status=403, reason="client")
            + event_line(ts=now, note="private field that must not leave the input")
        )
        command = (sys.executable, str(ROOT / "deploy/observe.py"), "--stdin", "--json")
        traced = subprocess.run((*command, "--trace", TRACE, "--check"), input=fixture, capture_output=True)
        full = subprocess.run((*command, "--errors", "--check"), input=fixture, capture_output=True)
        calls_only = subprocess.run((*command, "--check", "--max-5xx", "1"), input=fixture, capture_output=True)
        allowed = subprocess.run((*command, "--check", "--max-5xx", "1", "--max-call-failures", "1"),
                                 input=fixture, capture_output=True)
        self.assertEqual((traced.returncode, full.returncode, calls_only.returncode, allowed.returncode), (0, 1, 1, 0))
        self.assertEqual([e["id"] for e in json.loads(traced.stdout)["events"]], [TRACE])
        self.assertEqual([e["status"] for e in json.loads(full.stdout)["events"]], [404, 503, 403])
        self.assertNotIn(b"private field", traced.stdout + traced.stderr + full.stdout + full.stderr)

    def test_gate_reports_missing_observations(self):
        command = (sys.executable, str(ROOT / "deploy/observe.py"), "--stdin", "--json", "--check")
        empty = subprocess.run(command, input=b"", capture_output=True)
        unrelated = subprocess.run(
            (*command, "--trace", OTHER), input=event_line(ts=time.time_ns() // 1_000_000), capture_output=True,
        )
        self.assertEqual((empty.returncode, unrelated.returncode), (2, 2))
        self.assertEqual(json.loads(unrelated.stdout)["events"], [])


if __name__ == "__main__":
    unittest.main()
