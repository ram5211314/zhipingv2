"""Generate a portable HTML snapshot from the structured HTTP log window."""

from __future__ import annotations

import argparse
from collections import defaultdict
from datetime import datetime
from html import escape
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

if __package__:
    from .observe import DOCKER_TIMEOUT, ROOT, SERVICES, LogWindow, SourceError, positive_int
else:
    from observe import DOCKER_TIMEOUT, ROOT, SERVICES, LogWindow, SourceError, positive_int


PROJECT = "zhipingv2"
RESOURCE_SERVICES = SERVICES | {"db", "redis", "mongo", "nacos", "search", "objects", "kafka"}
GATEWAY_ROUTES = frozenset((
    "/api/jobs", "/api/jobs/search", "/api/workspace", "/api/resume", "/api/files", "/api/session",
    "/api/applications", "/api/admin/jobs", "/api/recruiter/jobs", "/api/recruiter/applications",
    "/api/ai/chat", "/api/ai/chat/verify", "/api/ai/interview", "/api/ai/recommendations",
    "/api/ai/recommendations/verify", "/api/ai/draft", "/api/ai/parse", "/api/ai/match",
    "/api/ai/parse/tasks", "/api/ai/parse/tasks/latest", "/api/actions/{type}", "/api/jobs/{id}",
    "/api/files/{id}", "/api/applications/{id}", "/api/ai/parse/tasks/{id}", "/api/ai/draft/{id}",
))
MAX_CONTAINERS = 48
MAX_REQUESTS = 50
MAX_STEPS = 20
CONTAINER_ID = re.compile(r"[0-9a-f]{12,64}")
PERCENT = re.compile(r"[0-9]{1,5}(?:\.[0-9]{1,3})?%")
MEMORY = re.compile(r"[0-9]{1,8}(?:\.[0-9]{1,4})?(?:[KMGTPE]i?B|B)")
STATES = {
    "created": "已创建", "running": "运行中", "paused": "已暂停", "restarting": "正在重启",
    "removing": "正在移除", "exited": "已退出", "dead": "已停止",
}
HEALTH = {"healthy": "健康", "unhealthy": "异常", "starting": "健康检查中"}
REASONS = {
    "ok": "完成", "client": "客户端错误", "server": "服务端错误", "timeout": "超时",
    "unavailable": "不可用", "cancelled": "已取消", "exception": "异常", "limited": "已限流",
}
STYLE = """
:root {
  color-scheme: dark; --ink:#edf7f5; --muted:#a5b9bf; --line:#263d43; --panel:#13272d;
  --accent:#6ce6ba; --danger:#ffac9d; --warning:#f1ce91;
  font: 15px/1.55 'Microsoft YaHei UI','PingFang SC',system-ui,sans-serif;
  background:#0c1d22; color:var(--ink);
}
* { box-sizing:border-box; }
body { margin:0; background:radial-gradient(ellipse 40rem 27rem at 82% 0%,#183c40,transparent); }
main { width:min(1160px,100% - 64px); margin:auto; padding:46px 0 52px; }
header { display:flex; align-items:end; justify-content:space-between; gap:24px; margin-bottom:34px; }
header small { color:var(--accent); font-weight:650; letter-spacing:.16em; }
h1,h2,p { margin:0; }
h1 { font-size:clamp(30px,5vw,48px); line-height:1.2; margin-top:7px; }
h2 { font-size:22px; letter-spacing:.035em; }
.metadata { color:var(--muted); text-align:right; font-size:13px; white-space:nowrap; }
.metadata strong { display:block; color:var(--ink); margin-bottom:4px; }
.section-head { display:flex; justify-content:space-between; align-items:end; gap:12px; margin-bottom:13px; }
.section-head p,.subtle { color:var(--muted); font-size:13px; }
.cards { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:12px; margin:0; }
.card { min-width:0; padding:16px 18px; border:1px solid var(--line); border-radius:14px; background:var(--panel); }
.card dt { color:var(--muted); font-size:13px; }
.card dd { margin:4px 0; color:var(--accent); font-size:clamp(18px,3.3vw,32px); font-weight:700; overflow-wrap:anywhere; }
.card span { display:block; color:var(--muted); font-size:12px; }
.card dd small { font-size:15px; }
.card dd.bad,.bad { color:var(--danger); }
.num, time { font-variant-numeric:tabular-nums; }
section { margin-top:32px; }
.panel { border:1px solid var(--line); border-radius:14px; background:var(--panel); overflow:auto; }
table { width:100%; border-collapse:collapse; font-variant-numeric:tabular-nums; }
th,td { padding:11px 15px; border-bottom:1px solid var(--line); text-align:left; white-space:nowrap; }
th { color:var(--muted); font-size:12px; letter-spacing:.03em; font-weight:600; }
tr:last-child td { border:0; }
.bar-cell { min-width:54px; width:16%; }
meter { display:block; width:100%; height:9px; border:0; background:#2a4145; border-radius:8px; }
meter::-webkit-meter-bar { background:#2a4145; border:0; }
meter::-webkit-meter-optimum-value { background:var(--accent); }
meter::-moz-meter-bar { background:var(--accent); }
.notice { padding:10px 15px; margin-top:12px; border:1px solid #645336; border-radius:9px; color:var(--warning); background:#292a21; }
.empty { color:var(--muted); margin:0; padding:18px; }
.filter { display:flex; align-items:center; gap:8px; color:var(--ink); white-space:nowrap; font-size:13px; }
.filter input { width:16px; height:16px; accent-color:var(--accent); }
.filter[hidden], [hidden] { display:none; }
.trace:not(:last-child) { border-bottom:1px solid var(--line); }
summary { display:grid; grid-template-columns:18px 56px minmax(0,1fr) max-content 74px 58px; align-items:center;
  gap:10px; min-height:46px; padding:7px 15px; cursor:pointer; list-style:none; }
summary::-webkit-details-marker { display:none; }
summary::before { content:'›'; color:var(--accent); font-size:22px; line-height:1; }
.trace[open] summary { background:#1d373b; }
.trace[open] summary::before { transform:rotate(90deg); }
summary:hover { background:#1d373b; }
:focus-visible { outline:2px solid var(--accent); outline-offset:-2px; }
.badge { justify-self:start; border-radius:5px; background:#1d423b; color:#a8f2d9; padding:1px 7px; font-size:12px; font-weight:700; }
.badge.bad { background:#4b2d2c; color:var(--danger); }
.trace-body { padding:13px 15px 14px; background:#102328; overflow:auto; }
.trace-body p { margin:0 0 7px; }
.trace-body th,.trace-body td { padding:7px 10px; }
.trace-body code { overflow-wrap:anywhere; }
.trace-route { margin-left:12px; color:var(--accent); overflow-wrap:anywhere; }
.method { color:var(--muted); }
@media(max-width:680px) {
  main { width:calc(100% - 32px); padding-top:28px; }
  header { display:block; margin-bottom:24px; }
  .metadata { margin-top:14px; text-align:left; }
  .cards { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .card { padding:12px; }
  summary { grid-template-columns:12px 36px minmax(0,1fr) max-content 36px; gap:6px; padding:7px 10px; font-size:12px; }
  summary .method { display:none; }
  .trace-route { display:block; margin:0; }
  .section-head { align-items:center; }
  th,td { padding:9px 10px; }
}
"""

FILTER_SCRIPT = """
const filter = document.getElementById('errors');
const traces = document.querySelectorAll('.trace');
const empty = document.getElementById('filter-empty');
filter.closest('label').hidden = false;
const updateFilter = () => {
  let shown = 0;
  for (const trace of traces) {
    trace.hidden = filter.checked && trace.dataset.error !== '1';
    if (!trace.hidden) shown++;
  }
  empty.hidden = shown !== 0;
};
filter.addEventListener('change', updateFilter);
updateFilter();
"""


def docker_output(*arguments):
    return subprocess.run(
        ("docker", *arguments), cwd=ROOT, check=True, capture_output=True,
        encoding="utf-8", errors="strict", timeout=DOCKER_TIMEOUT,
    ).stdout


def docker_records(output):
    """Compose releases emit either a JSON array or one object per line."""
    output = output.strip()
    if not output:
        return []
    data = json.loads(output) if output.startswith("[") else [json.loads(line) for line in output.splitlines() if line]
    return [item for item in data if isinstance(item, dict)]


def collect_resources(project=PROJECT):
    errors = (OSError, subprocess.SubprocessError, ValueError)
    try:
        containers = docker_records(docker_output("compose", "-p", project, "ps", "--all", "--format", "json"))
    except errors:
        return [], "无法读取 Compose 容器状态。"

    resources = {}
    for container in containers:
        uid, service = container.get("ID"), container.get("Service")
        if container.get("Project") != project or not isinstance(uid, str) or not CONTAINER_ID.fullmatch(uid):
            continue
        if isinstance(service, str) and service in RESOURCE_SERVICES:
            state, health = container.get("State"), container.get("Health")
            resources[uid] = {
                "service": service, "state": STATES.get(state, "未知") if isinstance(state, str) else "未知",
                "health": HEALTH.get(health, "—") if isinstance(health, str) else "—",
                "running": state == "running", "cpu": "—", "memory": "—", "memory_percent": "—", "restarts": "—",
            }

    keys = sorted(resources, key=lambda uid: (resources[uid]["service"], uid))
    note = "仅显示前 48 个匹配的容器。" if len(keys) > MAX_CONTAINERS else ""
    keys = keys[:MAX_CONTAINERS]
    if not keys:
        return [], "未找到项目的受支持容器。"

    try:
        for line in docker_output("inspect", "--format", "{{.Id}} {{.RestartCount}}", *keys).splitlines():
            uid, separator, count = line.strip().partition(" ")
            if not separator or not re.fullmatch(r"[0-9]{1,12}", count) or not CONTAINER_ID.fullmatch(uid):
                continue
            match = next((key for key in keys if uid.startswith(key)), None)
            if match:
                resources[match]["restarts"] = count
    except errors:
        note += "容器重启次数暂不可用。"

    running = [uid for uid in keys if resources[uid]["running"]]
    if running:
        try:
            stats = docker_output("stats", "--no-stream", "--format", "{{json .}}", *running)
            for row in docker_records(stats):
                uid = row.get("ID") or row.get("Container")
                if not isinstance(uid, str) or not CONTAINER_ID.fullmatch(uid):
                    continue
                match = next((key for key in running if key.startswith(uid) or uid.startswith(key)), None)
                if not match:
                    continue
                for field, label in (("cpu", "CPUPerc"), ("memory_percent", "MemPerc")):
                    value = row.get(label)
                    if isinstance(value, str) and PERCENT.fullmatch(value):
                        resources[match][field] = value
                usage = row.get("MemUsage")
                if isinstance(usage, str):
                    amounts = [amount.strip() for amount in usage.split("/")]
                    if len(amounts) == 2 and all(MEMORY.fullmatch(amount) for amount in amounts):
                        resources[match]["memory"] = " / ".join(amounts)
        except errors:
            note += "容器 CPU 和内存采样暂不可用。"
    return [resources[uid] for uid in keys], note


def clock(timestamp, day=False):
    local = datetime.fromtimestamp(timestamp / 1000).astimezone()
    if day:
        return local.strftime("%Y-%m-%d %H:%M:%S %z")
    return local.strftime("%H:%M:%S") + f".{timestamp % 1000:03d}"


def table(labels, rows, attrs=""):
    headings = "".join(f'<th scope="col">{escape(label)}</th>' for label in labels)
    return f'<table{attrs}><thead><tr>{headings}</tr></thead><tbody>{"".join(rows)}</tbody></table>'


def cells(values):
    return "".join(f"<td>{escape(str(value))}</td>" for value in values)


def milliseconds(value):
    return f"{value:,}" if value < 1_000_000_000 else "≥ 1,000,000,000"


def service_table(services):
    if not services:
        return '<p class="empty">窗口内没有 HTTP 事件。</p>'
    peak = max(item["requests"] for item in services)
    rows = []
    for row in sorted(services, key=lambda item: (-item["requests"], item["service"], item["kind"])):
        count = row["requests"]
        values = (
            row["service"], "入站" if row["kind"] == "in" else "出站", f"{count:,}",
            f"{row['requests_per_second']:.2f}", row["client_errors"], row["server_errors"],
            f"{row['error_rate']:.1%}", row["slow_requests"], f"{milliseconds(row['p95_ms'])} ms",
        )
        meter = f'<td class="bar-cell"><meter aria-label="相对请求量" max="{peak}" value="{count}"></meter></td>'
        rows.append(f"<tr>{cells(values)}{meter}</tr>")
    return table(("服务", "方向", "事件数", "次/秒", "4xx", "5xx", "错误率", "慢请求", "P95", "相对请求量"), rows)


def resource_section(snapshot):
    if snapshot is None:
        return ""
    resources, note = snapshot
    rows = [f"<tr>{cells(row[key] for key in ('service', 'state', 'health', 'restarts', 'cpu', 'memory', 'memory_percent'))}</tr>"
            for row in resources]
    body = table(("服务", "状态", "健康", "重启次数", "CPU", "内存使用 / 上限", "内存占比"), rows) if rows else ""
    warning = f'<p class="empty">{escape(note)}</p>' if note else ""
    return ('<section aria-labelledby="resources"><div class="section-head"><h2 id="resources">容器资源</h2>'
            '<p>生成时采样</p></div><div class="panel">' + body + warning + '</div></section>')


def select_traces(events):
    by_id = defaultdict(list)
    for event in events:
        by_id[event["id"]].append(event)
    traces = []
    for steps in by_id.values():
        gateway = next((step for step in reversed(steps) if step["service"] == "gateway" and step["kind"] == "in"), None)
        if gateway is not None:
            severity = max(step["status"] // 100 for step in steps)
            traces.append((gateway, steps, severity))
    traces.sort(key=lambda entry: (-max(3, entry[2]), -entry[0]["ts"], entry[0]["id"]))
    return traces[:MAX_REQUESTS], len(traces)


def trace_details(number, gateway, steps, severity):
    first_start = min(step["ts"] for step in steps)
    selected = sorted(steps, key=lambda step: (step is not gateway, -max(3, step["status"] // 100), -step["ts"]))[:MAX_STEPS]
    selected.sort(key=lambda step: (step["ts"], step is not gateway, step["service"]))
    rows = []
    for step in selected:
        time_label = f"+{milliseconds(step['ts'] - first_start)} ms"
        call = step["service"] if step["kind"] == "in" else f"{step['service']} → {step['peer']}"
        data = cells((time_label, call, "入站" if step["kind"] == "in" else "出站", step["method"]))
        badge_class = "badge bad" if step["status"] >= 400 else "badge"
        status = f'<td><span class="{badge_class}">{step["status"]}</span></td>'
        rows.append(f"<tr>{data}{status}{cells((f'{milliseconds(step["ms"])} ms', REASONS.get(step['reason'], '未知')))}</tr>")
    has_error = severity >= 4
    status_class = "badge bad" if has_error else "badge"
    note = f" · 显示 {MAX_STEPS} / {len(steps)} 个事件" if len(steps) > MAX_STEPS else ""
    outcome = "含错误" if has_error else "正常"
    route = gateway["route"] if gateway["route"] in GATEWAY_ROUTES else "/other"
    timeline = table(("相对开始", "服务 / 下游", "方向", "方法", "状态码", "耗时", "结果"), rows)
    return f'''<details class="trace" data-error="{int(has_error)}">
  <summary><span class="num">#{number:02d}</span><span><time>{clock(gateway['ts'])}</time>
    <code class="trace-route">{escape(route)}</code></span><span class="method">{escape(gateway['method'])}</span>
    <span class="num">{milliseconds(gateway['ms'])} ms</span><span class="{status_class}" aria-label="网关状态码 {gateway['status']} · {outcome}">{gateway['status']}</span>
  </summary>
  <div class="trace-body"><p class="subtle">请求 ID <code>{escape(gateway['id'])}</code> · {outcome}{note}</p>{timeline}</div>
</details>'''


def render(summary, resources=None):
    services = summary["services"]
    traces, total_traces = select_traces(summary["events"])
    gateway = next((row for row in services if row["service"] == "gateway" and row["kind"] == "in"), None)
    count = gateway["requests"] if gateway else 0
    errors = gateway["client_errors"] + gateway["server_errors"] if gateway else 0
    p95 = f'{milliseconds(gateway["p95_ms"])} <small>ms</small>' if gateway else "—"
    error_rate = f'{gateway["error_rate"]:.1%}' if gateway else "—"
    events = sum(row["requests"] for row in services)
    active_services = len({row["service"] for row in services})
    source = "本地日志" if resources is None else "Docker Compose"
    truncation = '<p class="notice" role="status">达到日志采集上限，窗口统计可能不完整。</p>' if summary["truncated"] else ""
    if traces:
        filter_control = '<label class="filter" hidden><input id="errors" type="checkbox">仅看错误请求</label>'
        trace_body = "".join(trace_details(index, *trace) for index, trace in enumerate(traces, start=1))
        trace_body += '<p id="filter-empty" class="empty" hidden>所列请求中没有错误。</p>'
        script = f"<script>{FILTER_SCRIPT}</script>"
    else:
        filter_control = script = ""
        trace_body = '<p class="empty">窗口内没有可展开的网关请求。</p>'
    return f'''<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>智聘云图 · 观测报告</title><style>{STYLE}</style></head>
<body><main>
  <header><div><small>智聘云图</small><h1>运行观测报告</h1></div>
    <div class="metadata"><strong>最近 {summary['window_seconds'] // 60} 分钟 · {source}</strong>
      生成于 <time>{clock(summary['generated_at_ms'], day=True)}</time></div></header>
  <dl class="cards">
    <div class="card"><dt>网关请求</dt><dd class="num">{count:,}</dd><span>窗口内网关入站请求</span></div>
    <div class="card"><dt>网关错误率</dt><dd class="num{' bad' if errors else ''}">{error_rate}</dd><span>{errors:,} 次 4xx / 5xx</span></div>
    <div class="card"><dt>网关 P95 耗时</dt><dd class="num">{p95}</dd><span>95% 的请求在此耗时以内</span></div>
    <div class="card"><dt>HTTP 事件</dt><dd class="num">{events:,}</dd><span>覆盖 {active_services} 个服务的入站和出站</span></div>
  </dl>{truncation}
  <section aria-labelledby="services"><div class="section-head"><h2 id="services">服务分布</h2><p>慢请求 ≥ 1,000 ms</p></div>
    <div class="panel">{service_table(services)}</div></section>
  {resource_section(resources)}
  <section aria-labelledby="traces"><div class="section-head"><div><h2 id="traces">请求调用链</h2>
    <p>显示 {len(traces)} / {total_traces} 条网关请求，5xx 与 4xx 优先 · 展开查看时间线</p></div>{filter_control}</div>
    <div class="panel">{trace_body}</div></section>
</main>{script}</body></html>'''


def main(argv=None):
    parser = argparse.ArgumentParser(description="生成智聘云图离线 HTML 观测报告。")
    parser.add_argument("--output", required=True, type=Path, help="输出 HTML 路径")
    parser.add_argument("--minutes", type=positive_int, default=15, help="窗口分钟数，默认 15")
    parser.add_argument("--log-dir", type=Path, action="append", help="读取目录内的 .log 文件，可重复指定目录")
    args = parser.parse_args(argv)
    if args.minutes > 1440:
        parser.error("--minutes 最大为 1440。")
    if args.output.suffix.lower() != ".html":
        parser.error("--output 请指定 .html 文件。")

    window = LogWindow()
    seconds = args.minutes * 60
    previous_project = os.environ.get("COMPOSE_PROJECT_NAME")
    project = previous_project or PROJECT
    try:
        if args.log_dir:
            window.read_directories(args.log_dir)
        else:
            os.environ["COMPOSE_PROJECT_NAME"] = project
            try:
                window.read_docker(seconds)
            finally:
                if previous_project is None:
                    del os.environ["COMPOSE_PROJECT_NAME"]
                else:
                    os.environ["COMPOSE_PROJECT_NAME"] = previous_project
        summary = window.summarize(seconds, time.time_ns() // 1_000_000, 1000, True, False)
    except SourceError as error:
        print(error, file=sys.stderr)
        return 2
    except (OSError, subprocess.SubprocessError, UnicodeError):
        print("无法读取日志，请检查日志来源或 Docker Compose 配置。", file=sys.stderr)
        return 2

    resources = None if args.log_dir else collect_resources(project)
    try:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(render(summary, resources), encoding="utf-8")
    except OSError:
        print("无法写入 HTML，请检查输出目录和权限。", file=sys.stderr)
        return 2
    print("已生成智聘云图观测报告。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
