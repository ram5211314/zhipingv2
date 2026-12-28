"""Exercise job recommendations through the gateway on an isolated offline stack."""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import runpy
import secrets
import sys


RECOMMEND = "/ai/recommendations"
VERIFY = RECOMMEND + "/verify"
SUPPORTED = "有原文依据"
UNCERTAIN = "待核实"
MISSING = "未提及"
STATES = {SUPPORTED, UNCERTAIN, MISSING}
ITEM_FIELDS = {"id", "title", "company", "salary", "city", "district", "requirements", "version",
               "stamp", "semantic", "source", "remote", "rows", "groups"}
PUBLIC_FIELDS = ("id", "title", "company", "salary", "city", "district", "requirements")
REQUIREMENTS = "需要 Vue、React 任选其一。另需 Java 且 SQL。"

# Expected labels refer to the seven fixed jobs in semantic-smoke.py. A dash means abstain.
PROFILES = (
    ("J01", "使用 JavaScript 改造商品列表，负责前端埋点和首屏体验。"),
    ("J02", "项目经历：用 SQL 和 Apache ECharts 制作销售趋势报表。"),
    ("J03", "在食品仓库负责库存盘点，记录低温食品入库和出库信息。"),
    ("J04", "工作经历：负责机械装配和巡检，处理车间生产线的异常噪声。"),
    ("J05", "技能：场地对接、活动方案。负责策划并跟进新品发布会。"),
    ("J06", "工作经历：负责供应商合规审核与合同管理。"),
    ("J07", "项目经历：参与园艺和灌溉工作，为小区绿植浇水、修剪。"),
    ("J01", "在电商团队负责首屏加载提速，压缩静态资源，缩短打开网页时的等待。"),
    ("J02", "为销售团队搭建数据看板，用柱状图展示不同地区的营收。"),
    ("J03", "负责冻品存放和进货管理，每天记录冷库温度与保质期。"),
    ("J04", "排查车间机器故障，维护设备并恢复生产。"),
    ("J05", "负责品牌发布会现场落地，与场馆和嘉宾确认时间表。"),
    ("J06", "负责审核采购协议，逐条核实交货周期、付款约定和违约责任。"),
    ("J07", "负责公园绿化，修剪树木，给草坪浇水并观察植物长势。"),
    ("-", "我是虚构账户，没有使用过 JavaScript。"),
    ("-", "曾负责合唱团排练，组织声部分组训练。"),
    ("-", "开展合唱指挥并协助排练。"),
    ("-", "负责声乐课程，组织合唱团排练。"),
    ("-", "负责儿童课程授课与口语培训。"),
    ("-", "擅长钢琴演奏和乐理教学。"),
    ("-", "喜爱户外运动。"),
    ("-", "从事餐饮服务和烘焙，制作各类面包。"),
    ("J01", "页面性能优化工程师，负责首屏加载提速，减少网页渲染等待。"),
    ("J03", "负责货品清点及低温库房日常维护。"),
    ("J06", "协助客户签订采购条款，明确支付时间与交货义务。"),
    ("J07", "定期给园区里的树木剪枝，维护草坪。"),
    ("J01", "让网页打开更快，压缩图片减少首屏等待。"),
    ("J05", "策划展会，邀请嘉宾并安排现场流程。"),
    ("J04", "对生产线机械做定期保养。"),
    ("J02", "制作销售可视化仪表盘，追踪收入。"),
)


def nonempty(value):
    return isinstance(value, str) and bool(value.strip())


def check_result(result, resume, private_markers):
    assert set(result) == {"version", "semantic", "enabled", "items"}, "unexpected recommendation fields"
    version = result["version"]
    assert type(version) is int and version == resume["version"], "recommendations use the wrong resume version"
    assert result["semantic"] in {"local", "elasticsearch", "unavailable", "unused"}, "unknown retrieval source"
    assert result["enabled"] is False, "offline fixture exposed remote generation as enabled"
    items = result["items"]
    assert isinstance(items, list) and len(items) <= 3, "recommendations exceed the three-job limit"
    serialized = json.dumps(result, ensure_ascii=False)
    assert all(marker not in serialized for marker in private_markers), "recommendations returned an unrelated resume line"
    lines = resume["content"].splitlines()
    stamps = set()
    by_id = {}
    for item in items:
        assert set(item) == ITEM_FIELDS, "unexpected recommendation item fields"
        job_id, stamp = item["id"], item["stamp"]
        assert type(job_id) is int and job_id > 0 and job_id not in by_id, "invalid or repeated job ID"
        assert nonempty(stamp) and stamp not in stamps, "missing or repeated verification stamp"
        assert type(item["version"]) is int and item["version"] == version, "item uses the wrong resume version"
        assert item["remote"] is False and item["source"] == "本地规则核对", "incorrect offline attribution"
        assert type(item["semantic"]) is bool, "invalid semantic retrieval flag"
        assert isinstance(item["rows"], list) and isinstance(item["groups"], list), "invalid evidence lists"
        by_id[job_id] = item
        stamps.add(stamp)

        labels = set()
        for row in item["rows"]:
            assert set(row) == {"label", "state", "citations", "explanation", "question"}, "unexpected evidence fields"
            label, state = row["label"], row["state"]
            assert nonempty(label) and label not in labels and state in STATES, "invalid or repeated evidence row"
            labels.add(label)
            assert nonempty(row["explanation"]) and nonempty(row["question"]), "missing evidence explanation or question"
            citations = row["citations"]
            assert isinstance(citations, list), "invalid citations"
            if state == SUPPORTED:
                assert citations, f"missing evidence for {label}"
            if state == MISSING:
                assert not citations, f"unmentioned skill {label} has citations"
            for citation in citations:
                assert set(citation) == {"line", "quote"}, "unexpected citation fields"
                line, quote = citation["line"], citation["quote"]
                assert type(line) is int and 1 <= line <= len(lines), f"invalid line number for {label}"
                assert nonempty(quote) and quote in lines[line - 1], f"citation for {label} differs from the stored line"

        for group in item["groups"]:
            assert set(group) == {"operator", "labels", "state"}, "unexpected group fields"
            assert group["operator"] in {"ANY", "ALL"} and group["state"] in STATES, "invalid skill group"
            members = group["labels"]
            assert isinstance(members, list) and len(members) >= 2 and set(members) <= labels, "invalid group labels"
    return by_id


def check_skills(item, expected_rows, all_state):
    evidence = {row["label"]: (row["state"], {citation["line"] for citation in row["citations"]})
                for row in item["rows"]}
    assert evidence == expected_rows, "incorrect skill states or citation line numbers"
    groups = item["groups"]
    assert len(groups) == 2, "expected one alternative group and one combined group"
    assert {(group["operator"], frozenset(group["labels"])): group["state"] for group in groups} == {
        ("ANY", frozenset({"Vue", "React"})): SUPPORTED,
        ("ALL", frozenset({"Java", "SQL"})): all_state,
    }, "incorrect alternatives or combined requirements"


def proof(item):
    return {"version": item["version"], "items": [{"id": item["id"], "stamp": item["stamp"]}]}


def exercise(docker):
    tests = Path(__file__).parent
    helpers = runpy.run_path(str(tests / "attachments-smoke.py"))
    search = runpy.run_path(str(tests / "search-smoke.py"))
    call, client, compose = (helpers[name] for name in ("call", "client", "compose"))
    login, publish, approve, wait_for = (search[name] for name in ("login", "publish", "approve", "wait_for"))
    guest = client()
    recruiter, _ = login("qinghe.hr", "RECRUITER")
    admin, _ = login("admin", "ADMIN")
    marker = secrets.token_hex(6)
    private_markers = tuple(f"recommend-{label}-{marker}" for label in ("first", "second", "other", "forged"))
    first_marker, second_marker, other_marker, forged_marker = private_markers
    first = f"虚构档案 {first_marker}\n使用 React 开发虚构网页。\n\n没有使用过 Vue。\n使用 Java 开发虚构服务。"
    second = f"虚构档案 {second_marker}\n使用 Vue 开发组件。\n\n使用 Java 开发接口。\n\n使用 SQL 统计数据。"
    other_content = f"虚构档案 {other_marker}\n使用 Vue 开发组件。\n没有用过 React。"
    filters = {"city": f"虚构云杉市-{marker}", "district": "演示区", "experience": "1–3年",
               "education": "本科", "category": f"推荐验收-{marker}", "channel": "社会招聘"}
    negative_filter = filters | {"district": "否定区"}
    unrelated_filter = filters | {"district": "无关区"}
    semantic_filter = filters | {"district": "语义区"}

    def post(session, path, payload, expected=200):
        try:
            body, headers = call(session, path, "POST", payload, expected, raw=True)
        except AssertionError as error:
            # The shared status failure includes response bytes, which may contain the private resume.
            details = error.args[0]
            raise AssertionError(details[:4] if isinstance(details, tuple) else details) from None
        directives = {value.strip() for value in headers.get("Cache-Control", "").lower().split(",")}
        assert "no-store" in directives, f"{path} response with status {expected} can be cached"
        if expected == 200:
            try:
                return json.loads(body)
            except ValueError:
                raise AssertionError(f"{path} did not return JSON") from None
        assert not any(fragment.encode() in body for fragment in private_markers), f"{path} error exposed private text"

    def recommend(session, resume, selection, **extra):
        result = post(session, RECOMMEND, selection | extra)
        return result["semantic"], check_result(result, resume, private_markers)

    def verify(session, payload, resume):
        result = post(session, VERIFY, payload)
        assert set(result) == {"valid", "content"} and result["valid"] is True, "invalid verification response"
        assert result["content"] == resume["content"], "verification returned a different resume"

    def save(session, content, version):
        result = call(session, "/resume", "PUT", {"content": content, "version": version})
        assert result["version"] == version + 1 and result["content"] == content, "could not save the fixture resume"
        return result

    def close(job_id):
        result = call(recruiter, "/actions/jobStatus", "POST", {"id": job_id, "status": "CLOSED"})
        assert result["ok"], "could not close the fixture job"

    def snapshot(sessions, jobs):
        records = []
        for session in sessions:
            workspace = call(session, "/workspace")
            records.extend((call(session, "/resume"), call(session, "/applications")))
            records.extend(workspace[field] for field in ("interviews", "reports", "messages", "files", "favorites", "history"))
            if docker:
                records.append(workspace["notices"])
        records.extend(call(recruiter, f"/recruiter/applications?job_id={job_id}") for job_id in jobs)
        return records

    def sql(statement):
        return compose("exec", "-T", "db", "sh", "-ec",
                       'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u "$MYSQL_USER" "$MYSQL_DATABASE" -e "$1"',
                       "recommendation-fixtures", statement)

    def fixture_candidate(cleanup, suffix, local_username):
        if not docker:
            return login(local_username, "CANDIDATE")[0]
        username = f"recommend.{marker}.{suffix}"
        account_id = int(sql(f"""
            INSERT INTO accounts (username,password_hash,display_name,role)
            SELECT '{username}',password_hash,'Recommendation smoke candidate','CANDIDATE'
            FROM accounts WHERE username='candidate';
            SELECT LAST_INSERT_ID();
        """))
        assert account_id > 0, "could not create a disposable candidate"

        def remove():
            sql(f"""
                START TRANSACTION;
                DELETE FROM resume_versions WHERE candidate_id={account_id};
                DELETE FROM resumes WHERE candidate_id={account_id};
                DELETE FROM accounts WHERE id={account_id} AND username='{username}';
                COMMIT;
            """)

        cleanup.callback(remove)
        session, _ = login(username, "CANDIDATE")
        assert call(session, "/session")["user"]["id"] == account_id, "logged into the wrong fixture account"
        return session

    primary = filters | {"title": f"虚构应用开发岗位 {marker}", "salary": "10–15K", "skills": "Vue,React,Java,SQL",
                         "description": "维护虚构报名表，支持网页与后端服务。", "requirements": REQUIREMENTS}

    with ExitStack() as cleanup:
        owner = fixture_candidate(cleanup, "owner", "candidate")
        other = fixture_candidate(cleanup, "other", "demo.jiaqing")
        original_owner, original_other = (call(session, "/resume") for session in (owner, other))
        for session, status in ((guest, 401), (recruiter, 403), (admin, 403)):
            post(session, RECOMMEND, filters, status)
            post(session, VERIFY, {"version": 1, "items": [{"id": 1, "stamp": "fixture"}]}, status)

        def restore_resume(session, original):
            if original["version"] > 0:
                save(session, original["content"], call(session, "/resume")["version"])

        if docker:
            assert not original_owner["version"] and not original_other["version"], "fresh candidates have a resume"
            post(owner, RECOMMEND, filters, 409)
        else:
            assert original_owner["version"] and original_other["version"], "local demo accounts need existing resumes"
            cleanup.callback(restore_resume, owner, original_owner)
            cleanup.callback(restore_resume, other, original_other)

        owner_resume = save(owner, first, original_owner["version"])
        other_resume = save(other, other_content, original_other["version"])
        for invalid in ({"owner_id": 1}, {"version": owner_resume["version"]}, {"resume": forged_marker},
                        {"job_id": 1}, {"generate": "false"}):
            post(owner, RECOMMEND, filters | invalid, 400)

        def add(fields, *, approved=True):
            job_id = publish(recruiter, **fields)
            cleanup.callback(close, job_id)
            if approved:
                approve(admin, job_id)
            return job_id

        job = add(primary, approved=False)
        assert not recommend(owner, owner_resume, filters)[1], "pending job was recommended"
        approve(admin, job)
        negative = add(negative_filter | {"title": f"虚构冷链温控岗位 {marker}", "skills": "Vue",
                                          "description": "巡检冷库温控设备，登记冷冻货品进出库单。",
                                          "requirements": "需要熟悉 Vue。"})
        unrelated = add(unrelated_filter | {"title": f"虚构潮汐观测岗位 {marker}", "skills": "海洋监测",
                                            "description": "读取码头潮位仪，记录涌浪和潮汐数据。",
                                            "requirements": "熟悉浮标巡检与海水采样。"})
        jobs = [job, negative, unrelated]
        before = snapshot((owner, other), jobs)

        _, items = recommend(owner, owner_resume, filters)
        assert set(items) == {job}, "expected exactly the approved fixture job"
        item = items[job]
        public = call(guest, f"/jobs/{job}")
        assert all(item[field] == public[field] for field in PUBLIC_FIELDS), "recommendation differs from public job details"
        check_skills(item, {"Vue": (UNCERTAIN, {4}), "React": (SUPPORTED, {2}),
                            "Java": (SUPPORTED, {5}), "SQL": (MISSING, set())}, UNCERTAIN)
        original_proof = proof(item)
        verify(owner, original_proof, owner_resume)
        post(other, VERIFY, original_proof, 409)
        post(owner, VERIFY, original_proof | {"owner_id": 1}, 400)
        stamp = item["stamp"]
        bad_stamp = stamp[:-1] + ("0" if stamp[-1] != "0" else "1")
        post(owner, VERIFY, original_proof | {"items": [{"id": job, "stamp": bad_stamp}]}, 409)

        _, other_items = recommend(other, other_resume, filters, generate=False)
        assert set(other_items) == {job}, "other candidate did not receive their own recommendation"
        check_skills(other_items[job], {"Vue": (SUPPORTED, {2}), "React": (UNCERTAIN, {3}),
                                       "Java": (MISSING, set()), "SQL": (MISSING, set())}, MISSING)
        other_proof = proof(other_items[job])
        verify(other, other_proof, other_resume)
        post(owner, VERIFY, other_proof, 409)
        assert not recommend(owner, owner_resume, negative_filter)[1], "a negated skill qualified a job"
        assert not recommend(owner, owner_resume, unrelated_filter)[1], "an unrelated open job qualified"
        for name, mismatch in {"city": "虚构错市", "district": "虚构错区", "experience": "十年以上", "education": "博士",
                               "category": "虚构错类别", "channel": "校园招聘"}.items():
            assert not recommend(owner, owner_resume, filters | {name: mismatch})[1], f"recommendations ignored {name}"
        assert snapshot((owner, other), jobs) == before, "read-only requests changed recruitment or workspace records"
        print("PASS authorization, citation lines, negation, skill groups, empty results and hard filters", flush=True)

        owner_resume = save(owner, second, owner_resume["version"])
        post(owner, VERIFY, original_proof, 409)
        post(owner, VERIFY, original_proof | {"version": owner_resume["version"]}, 409)
        verify(other, other_proof, other_resume)
        item = recommend(owner, owner_resume, filters)[1][job]
        check_skills(item, {"Vue": (SUPPORTED, {2}), "React": (MISSING, set()),
                            "Java": (SUPPORTED, {4}), "SQL": (SUPPORTED, {6})}, SUPPORTED)
        current_proof = proof(item)
        verify(owner, current_proof, owner_resume)

        edited = primary | {"id": job, "title": f"虚构新版应用开发岗位 {marker}",
                            "requirements": REQUIREMENTS + "需整理项目记录。"}
        assert call(recruiter, "/actions/editJob", "POST", edited)["ok"], "could not edit the fixture job"
        approve(admin, job)
        post(owner, VERIFY, current_proof, 409)
        item = recommend(owner, owner_resume, filters)[1][job]
        assert item["title"] == edited["title"] and item["requirements"] == edited["requirements"], "stale job recommendation"
        current_proof = proof(item)
        verify(owner, current_proof, owner_resume)
        close(job)
        post(owner, VERIFY, current_proof, 409)
        assert not recommend(owner, owner_resume, filters)[1], "closed job remained eligible"

        limit_filter = filters | {"district": "上限区"}
        eligible = {add(primary | limit_filter | {"title": f"虚构应用开发岗位 {number} {marker}"}) for number in range(4)}
        capped = recommend(owner, owner_resume, limit_filter)[1]
        assert len(capped) == 3 and capped.keys() <= eligible, "expected three of four eligible jobs"
        batch = {"version": owner_resume["version"], "items": [proof(item)["items"][0] for item in capped.values()]}
        verify(owner, batch, owner_resume)
        print("PASS account, resume and job version isolation, closed job invalidation and three-job limit", flush=True)

        # This profile has no named skill in common with the job. It describes the same work in different words.
        semantic_job = add(semantic_filter | {"title": "页面性能优化工程师", "skills": "浏览器性能分析",
                                              "description": "负责网页首屏加载提速，减少页面渲染等待与资源体积。",
                                              "requirements": "能够诊断页面加载瓶颈并改善响应时间。"})
        other_resume = save(other, "页面性能优化工程师，负责首屏加载提速，减少网页渲染等待。", other_resume["version"])
        if docker:
            def vector_indexed():
                result = search["es"](search["ALIAS"] + "/_search", "POST", {"_source": False, "query": {"bool": {
                    "filter": [{"ids": {"values": [str(semantic_job)]}}, {"exists": {"field": "embedding"}}],
                }}})
                return [hit["_id"] for hit in result["hits"]["hits"]] == [str(semantic_job)]

            wait_for("the job vector in Elasticsearch", vector_indexed, timeout=60)

        semantic_source = "elasticsearch" if docker else "local"

        def semantic_ready():
            try:
                source, items = recommend(other, other_resume, semantic_filter)
            except AssertionError as error:
                if error.args == (("POST", RECOMMEND, 503, 200),):
                    return None
                raise
            return items.get(semantic_job) if source == semantic_source else None

        item = wait_for(f"semantic-only job via {semantic_source}", semantic_ready, timeout=60)
        assert item["semantic"] is True, "semantic-only job was not identified as semantic"
        semantic_proof = proof(item)
        verify(other, semantic_proof, other_resume)
        print(f"PASS semantic-only recommendation via {semantic_source}", flush=True)

        if docker:
            affected_jobs = [*jobs, *sorted(eligible), semantic_job]
            before = snapshot((owner, other), affected_jobs)
            try:
                compose("stop", "-t", "10", "ai")
                # Exact skill overlap still builds a shortlist when vector retrieval is unavailable.
                post(owner, RECOMMEND, limit_filter, 503)
                verify(other, semantic_proof, other_resume)
                verify(owner, batch, owner_resume)
            finally:
                compose("start", "ai")
            recovered = wait_for("recommendations after AI recovery", semantic_ready, timeout=60)
            assert recovered["semantic"] is True, "AI restart lost semantic recommendation"
            verify(other, proof(recovered), other_resume)
            assert snapshot((owner, other), affected_jobs) == before, "AI outage changed business records"
            print("PASS AI outage, independent verification and recovery", flush=True)

        # Keep these separate from the mutable jobs used in the version and outage scenarios.
        evaluation = filters | {"district": "对照区"}
        examples = runpy.run_path(str(tests / "semantic-smoke.py"))["JOBS"]
        published = {add(evaluation | fields): label for label, fields in examples.items()}
        if docker:
            def all_indexed():
                query = {"bool": {"filter": [{"ids": {"values": [str(i) for i in published]}},
                                              {"exists": {"field": "embedding"}}]}}
                result = search["es"](search["ALIAS"] + "/_search", "POST", {"_source": False, "query": query})
                return {int(hit["_id"]) for hit in result["hits"]["hits"]} == set(published)

            wait_for("all recommendation benchmark vectors", all_indexed, timeout=90)

        first_hits = abstained = extras = 0
        for number, (expected, text) in enumerate(PROFILES, start=1):
            other_resume = save(other, text, other_resume["version"])
            via, ranked = recommend(other, other_resume, evaluation)
            labels = [published[job_id] for job_id in ranked]
            if expected == "-":
                assert not labels, (number, "unrelated profile", labels)
                abstained += 1
            else:
                assert via == semantic_source, (number, via)
                assert labels[:1] == [expected], (number, expected, labels)
                first_hits += 1
                extras += len(labels) - 1
        print(f"PASS resume fixtures via {semantic_source}: top1={first_hits}, abstain={abstained}, extra={extras}",
              flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--docker", action="store_true", help="verify Elasticsearch and restart AI on Linux Actions")
    options = parser.parse_args()
    github_linux = (sys.platform == "linux" and os.getenv("GITHUB_ACTIONS") == "true"
                    and os.getenv("RUNNER_OS") == "Linux")
    if options.docker and not github_linux:
        parser.error("--docker requires the disposable Linux Actions stack")
    if not options.docker and os.getenv("ZHIPING_RECOMMEND_FIXTURE") != "1":
        parser.error("set ZHIPING_RECOMMEND_FIXTURE=1 on an isolated local offline stack or use Linux Actions with --docker")
    exercise(options.docker)


if __name__ == "__main__":
    main()
