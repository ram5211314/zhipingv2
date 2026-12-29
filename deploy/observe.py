"""Read the application's structured HTTP logs and report a recent time window."""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict, deque
from datetime import datetime
import json
from pathlib import Path
import re
import subprocess
import sys
from threading import Timer
import time


ROOT = Path(__file__).resolve().parents[1]
SERVICES = frozenset((
    "gateway", "server", "ai", "analytics", "notifications", "users",
    "companies", "jobs", "resumes", "applications", "fairs",
))
METHODS = frozenset(("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD", "OTHER"))
REASONS = frozenset(("ok", "client", "server", "timeout", "unavailable", "cancelled", "exception", "limited"))
PEERS = SERVICES | {"search", "nacos", "unknown"}
FIELDS = ("ts", "id", "service", "kind", "method", "route", "status", "ms", "peer", "reason")
FIELD_SET = frozenset(FIELDS)
MARKER = re.compile(rb"(?<![a-zA-Z0-9_])ZP_HTTP ")
TRACE_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
ROUTE = re.compile(r"/[a-z0-9/{}_-]{0,119}")
MAX_LINE_BYTES = 16 * 1024
MAX_FILE_BYTES = 8 * 1024 * 1024
MAX_FILES = 64
MAX_EVENTS = 50_000
DOCKER_TAIL = 5_000
DOCKER_TIMEOUT = 20


class SourceError(Exception):
    """Safe diagnostic text, without paths, secrets, or raw logs."""


def unique_object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate JSON keys")
    return result


def parse_event(line):
    marker = MARKER.search(line)
    if marker is None:
        return None
    try:
        event = json.loads(line[marker.end():].decode("utf-8"), object_pairs_hook=unique_object)
    except (ValueError, RecursionError):
        return None
    if not isinstance(event, dict) or event.keys() != FIELD_SET:
        return None
    if any(type(event[key]) is not int for key in ("ts", "status", "ms")):
        return None
    if any(type(event[key]) is not str for key in ("id", "service", "kind", "method", "route", "peer", "reason")):
        return None
    if not (event["ts"] >= 0 and 100 <= event["status"] <= 599 and event["ms"] >= 0):
        return None
    if not TRACE_ID.fullmatch(event["id"]) or not ROUTE.fullmatch(event["route"]):
        return None
    if event["service"] not in SERVICES or event["method"] not in METHODS or event["reason"] not in REASONS:
        return None
    if not ((event["kind"] == "in" and event["peer"] == "-")
            or (event["kind"] == "out" and event["peer"] in PEERS)):
        return None
    return {key: event[key] for key in FIELDS}


class LogWindow:
    def __init__(self, trace_id=None):
        self.trace_id = trace_id
        self.events = deque(maxlen=MAX_EVENTS)
        self.truncated = False
        self.latest_discarded_ts = -1

    def read(self, stream, docker_counts=None):
        while line := stream.readline(MAX_LINE_BYTES + 1):
            if docker_counts is not None:
                prefix, separator, _ = line.partition(b"| ")
                docker_counts[prefix.rstrip() if separator else b""] += 1
            if len(line) > MAX_LINE_BYTES:
                while line and not line.endswith(b"\n"):
                    line = stream.readline(MAX_LINE_BYTES + 1)
                self.truncated = True
                continue
            event = parse_event(line)
            if event is None or (self.trace_id and event["id"] != self.trace_id):
                continue
            if len(self.events) == MAX_EVENTS:
                self.latest_discarded_ts = max(self.latest_discarded_ts, self.events[0]["ts"])
            self.events.append(event)

    def read_directories(self, directories):
        try:
            files = {}
            for directory in directories:
                if not directory.is_dir():
                    raise SourceError("日志目录不存在或无法访问。")
                for path in directory.glob("*.log"):
                    if path.is_file() and not path.is_symlink():
                        files[path.resolve()] = path.stat().st_mtime_ns
            if not files:
                raise SourceError("日志目录内没有可读的 .log 文件。")
            ordered = sorted(files, key=lambda path: (files[path], path))
            self.truncated |= len(ordered) > MAX_FILES
            for path in ordered[-MAX_FILES:]:
                with path.open("rb") as stream:
                    size = stream.seek(0, 2)
                    offset = max(0, size - MAX_FILE_BYTES)
                    if offset:
                        self.truncated = True
                        stream.seek(offset - 1)
                        if stream.read(1) != b"\n":
                            while chunk := stream.readline(MAX_LINE_BYTES + 1):
                                if chunk.endswith(b"\n"):
                                    break
                    else:
                        stream.seek(0)
                    self.read(stream)
        except OSError:
            raise SourceError("读取日志目录失败。") from None

    def read_docker(self, seconds):
        compose = ("docker", "compose")
        discovered = subprocess.run(
            (*compose, "config", "--services"), cwd=ROOT, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, timeout=DOCKER_TIMEOUT, check=True,
        )
        services = sorted(SERVICES.intersection(discovered.stdout.decode("utf-8").splitlines()))
        if not services:
            raise SourceError("Compose 配置中没有受支持的应用服务。")
        command = (
            *compose, "logs", "--no-color", "--since", f"{seconds}s",
            "--tail", str(DOCKER_TAIL), *services,
        )
        counts = Counter()
        with subprocess.Popen(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
            timer = Timer(DOCKER_TIMEOUT, process.kill)
            timer.daemon = True
            timer.start()
            try:
                self.read(process.stdout, docker_counts=counts)
                if process.wait() != 0:
                    raise SourceError("Docker Compose 日志不可用或读取超时。")
            finally:
                timer.cancel()
        self.truncated |= any(count >= DOCKER_TAIL for count in counts.values())

    def summarize(self, seconds, now, slow_ms, include_events, errors_only):
        since = now - seconds * 1000
        groups = defaultdict(list)
        selected_events = []
        for event in self.events:
            if not since <= event["ts"] <= now:
                continue
            groups[(event["service"], event["kind"])].append(event)
            if include_events and (not errors_only or event["status"] >= 400):
                selected_events.append(event)

        services = []
        for (service, kind), events in sorted(groups.items()):
            duration = sorted(event["ms"] for event in events)
            requests = len(duration)
            client_errors = sum(400 <= event["status"] < 500 for event in events)
            server_errors = sum(event["status"] >= 500 for event in events)
            errors = client_errors + server_errors
            services.append({
                "service": service, "kind": kind, "requests": requests,
                "client_errors": client_errors, "server_errors": server_errors,
                "call_failures": errors if kind == "out" else 0,
                "requests_per_second": requests / seconds, "error_rate": errors / requests,
                "slow_requests": sum(value >= slow_ms for value in duration),
                "p95_ms": duration[(95 * requests + 99) // 100 - 1], "max_ms": duration[-1],
            })
        return {
            "window_seconds": seconds, "generated_at_ms": now, "services": services,
            "events": sorted(selected_events, key=lambda event: event["ts"]),
            "truncated": self.truncated or self.latest_discarded_ts >= since,
        }


def human_report(report):
    lines = [f"最近 {report['window_seconds'] / 60:g} 分钟的 HTTP 观测"]
    direction = {"in": "入站", "out": "出站"}
    for entry in report["services"]:
        lines.append(
            f"{entry['service']} {direction[entry['kind']]}  "
            f"{entry['requests']} 次，{entry['requests_per_second']:.2f} 次/秒，"
            f"4xx {entry['client_errors']}，5xx {entry['server_errors']}，"
            f"调用失败 {entry['call_failures']}，错误率 {entry['error_rate']:.1%}，"
            f"慢请求 {entry['slow_requests']}，"
            f"p95 {entry['p95_ms']} ms，最大 {entry['max_ms']} ms"
        )
    if not report["services"]:
        lines.append("窗口内没有匹配的 HTTP 事件。")
    for event in report["events"]:
        timestamp = datetime.fromtimestamp(event["ts"] / 1000).astimezone().isoformat(timespec="milliseconds")
        lines.append(
            f"{timestamp} {event['id']} {event['service']} {direction[event['kind']]} "
            f"{event['method']} {event['route']} {event['status']} "
            f"{event['ms']} ms {event['peer']} {event['reason']}"
        )
    if report["truncated"]:
        lines.append("达到日志采集上限，窗口统计可能不完整。")
    return "\n".join(lines)


def prometheus_report(report):
    namespace = "zhiping_http_"
    lines = []
    for metric, value in (("window_seconds", report["window_seconds"]), ("window_truncated", int(report["truncated"]))):
        lines.extend((f"# TYPE {namespace}{metric} gauge", f"{namespace}{metric} {value}"))
    for field, metric in (
        ("requests", "requests"), ("client_errors", "client_errors"), ("server_errors", "server_errors"),
        ("call_failures", "call_failures"), ("requests_per_second", "requests_per_second"),
        ("error_rate", "error_ratio"), ("slow_requests", "slow_requests"),
        ("p95_ms", "p95_seconds"), ("max_ms", "max_seconds"),
    ):
        name = namespace + metric
        lines.append(f"# TYPE {name} gauge")
        for entry in report["services"]:
            value = entry[field]
            if field.endswith("_ms"):
                seconds, milliseconds = divmod(value, 1000)
                value = f"{seconds}.{milliseconds:03d}"
            lines.append(f'{name}{{service="{entry["service"]}",kind="{entry["kind"]}"}} {value}')
    return "\n".join(lines)


def nonnegative_int(value):
    try:
        result = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError("请输入整数。") from None
    if result < 0:
        raise argparse.ArgumentTypeError("请输入非负整数。")
    return result


def positive_int(value):
    result = nonnegative_int(value)
    if not result:
        raise argparse.ArgumentTypeError("请输入大于 0 的整数。")
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description="查看智聘云图近期 HTTP 指标及请求调用链。")
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--log-dir", type=Path, action="append", help="读取目录内的 .log 文件，可重复指定目录")
    source.add_argument("--stdin", action="store_true", help="读取标准输入，默认来源为 Docker Compose")
    parser.add_argument("--minutes", type=positive_int, default=5, help="窗口分钟数，默认 5")
    parser.add_argument("--trace", help="查看指定小写 UUID 的调用链，指标及门禁也按该 UUID 筛选")
    parser.add_argument("--errors", action="store_true", help="只展示 4xx 和 5xx 事件，各项指标仍涵盖所选窗口")
    output = parser.add_mutually_exclusive_group()
    output.add_argument("--json", action="store_true", help="输出 JSON，每个快照单独一行")
    output.add_argument("--prometheus", action="store_true", help="输出 Prometheus 文本格式的窗口指标")
    parser.add_argument("--watch", type=positive_int, metavar="SECONDS", help="持续刷新，单位为秒")
    parser.add_argument("--check", action="store_true", help="5xx 或出站失败超阈值时退出 1，无可用数据时退出 2")
    parser.add_argument("--max-5xx", type=nonnegative_int, default=0, help="门禁允许的 5xx 次数，默认 0")
    parser.add_argument("--max-call-failures", type=nonnegative_int, default=0, help="门禁允许的出站失败次数，默认 0")
    parser.add_argument("--slow-ms", type=nonnegative_int, default=1000, help="达到此耗时即视为慢请求，默认 1000 毫秒")
    args = parser.parse_args(argv)
    if args.trace and not TRACE_ID.fullmatch(args.trace):
        parser.error("--trace 需要小写标准 UUID。")
    if args.stdin and args.watch:
        parser.error("--stdin 和 --watch 不能同时使用。")
    if args.minutes > 1440:
        parser.error("--minutes 最大为 1440。")
    if args.watch is not None and args.watch > 86400:
        parser.error("--watch 最大为 86400 秒。")

    seconds = args.minutes * 60
    try:
        while True:
            window = LogWindow(args.trace)
            if args.stdin:
                window.read(sys.stdin.buffer)
            elif args.log_dir:
                window.read_directories(args.log_dir)
            else:
                window.read_docker(seconds)
            now = time.time_ns() // 1_000_000
            report = window.summarize(seconds, now, args.slow_ms, args.trace or args.errors, args.errors)
            if args.json:
                print(json.dumps(report, ensure_ascii=True, separators=(",", ":")), flush=True)
            elif args.prometheus:
                print(prometheus_report(report), end="\n\n" if args.watch else "\n", flush=True)
            else:
                print(human_report(report), end="\n\n" if args.watch else "\n", flush=True)

            if args.check:
                server_errors = sum(entry["server_errors"] for entry in report["services"])
                call_failures = sum(entry["call_failures"] for entry in report["services"])
                if server_errors > args.max_5xx or call_failures > args.max_call_failures:
                    print("HTTP 事件超过门禁阈值。", file=sys.stderr)
                    return 1
                if report["truncated"]:
                    raise SourceError("日志窗口不完整，无法完成门禁判断。")
                if not report["services"]:
                    raise SourceError("窗口内没有匹配的 HTTP 事件，无法完成门禁判断。")
            if not args.watch:
                return 0
            time.sleep(args.watch)
    except KeyboardInterrupt:
        return 130
    except SourceError as error:
        print(error, file=sys.stderr)
    except (OSError, subprocess.SubprocessError, UnicodeError):
        print("无法读取指定日志来源，请检查输入及 Docker Compose 配置。", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
