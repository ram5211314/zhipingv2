"""Evaluate public job search with a fixed set of fictional jobs and queries."""

from contextlib import ExitStack
import os
from pathlib import Path
import runpy
import secrets
import sys
import time
from urllib.parse import urlencode


# These labels are stable across test runs. The API assigns a new ID to each job.
JOBS = {
    "J01": {
        "title": "页面性能优化工程师",
        "skills": "JavaScript、浏览器性能分析",
        "description": "负责改善网页响应，减少静态资源体积，缩短用户打开网页后的等待时间。",
        "requirements": "能分析渲染阻塞，制定前端性能指标。",
    },
    "J02": {
        "title": "可视化报表开发工程师",
        "skills": "SQL、Apache ECharts",
        "description": "从业务库提炼指标，用图形展示营收变化和各地区业绩。",
        "requirements": "能设计交互式图表，为业务团队提供经营分析。",
    },
    "J03": {
        "title": "冷链仓储管理员",
        "skills": "温控设备、库存盘点",
        "description": "登记生鲜货品出入库，核查冷库温湿度，跟踪批次和保质期。",
        "requirements": "熟悉低温仓库巡检与货品养护。",
    },
    "J04": {
        "title": "机械设备检修员",
        "skills": "机械装配、振动检测",
        "description": "巡查车间设备，排查传动部件故障，制定保养计划并记录维修结果。",
        "requirements": "能读懂装配图，熟悉常用机械诊断工具。",
    },
    "J05": {
        "title": "线下活动策划专员",
        "skills": "场地对接、活动方案",
        "description": "统筹品牌体验会的筹备工作，联络场地方，安排嘉宾和现场人员。",
        "requirements": "能编写执行手册并处理现场突发情况。",
    },
    "J06": {
        "title": "采购合约审查专员",
        "skills": "合同管理、供应商合规",
        "description": "审阅供应商协议的交付、付款和违约条款，记录修改意见并跟踪签约。",
        "requirements": "能识别合同履行中的商业风险。",
    },
    "J07": {
        "title": "景观植物养护技师",
        "skills": "园艺、灌溉、病虫害防治",
        "description": "负责公园绿化，修剪乔木灌木，定期给草坪施肥并处理病虫害。",
        "requirements": "熟悉常见观赏植物的生长习性。",
    },
}

# Query ID, query text, and the complete set of relevant job labels.
LITERAL_QUERIES = (
    ("L01", "页面性能优化", {"J01"}),
    ("L02", "可视化报表", {"J02"}),
)
PARAPHRASED_QUERIES = (
    ("S01", "首屏加载提速", {"J01"}),
    ("S02", "搭建数据看板", {"J02"}),
    ("S03", "冻品存放和进货管理", {"J03"}),
    ("S04", "帮工厂恢复坏掉的机器", {"J04"}),
    ("S05", "负责品牌发布会现场落地", {"J05"}),
)

TOP_K = 5


def item_ids(result):
    return [job["id"] for job in result["items"]]


def evaluate(search, published, filters, source, semantic_source):
    labels = {job_id: label for label, job_id in published.items()}
    print("Fixture IDs " + ", ".join(f"{label}={job_id}" for label, job_id in published.items()), flush=True)

    def run_group(group, queries):
        totals = dict.fromkeys(("keyword", "hybrid"), 0)
        elapsed_totals = dict.fromkeys(totals, 0.0)
        expected_total = sum(len(relevant) for _, _, relevant in queries)
        for query_id, query, relevant in queries:
            results = {}
            for mode, expected_source in (("keyword", "disabled"), ("hybrid", semantic_source)):
                started = time.perf_counter()
                result = search(query, mode, **filters)
                elapsed_ms = (time.perf_counter() - started) * 1000
                assert result["source"] == source and result["semanticSource"] == expected_source, (query_id, result)
                ids = item_ids(result)
                assert set(ids) <= labels.keys(), (query_id, mode, ids)
                top = [labels[job_id] for job_id in ids[:TOP_K]]
                hits = [label for label in top if label in relevant]
                totals[mode] += len(hits)
                elapsed_totals[mode] += elapsed_ms
                results[mode] = result
                print(f"{query_id} {mode} Recall@{TOP_K}={len(hits)}/{len(relevant)} "
                      f"expected={','.join(sorted(relevant))} hits={','.join(hits) or '-'} "
                      f"top={','.join(top) or '-'} {elapsed_ms:.1f} ms "
                      f"source={result['source']}/{result['semanticSource']}", flush=True)

            keyword_ids = set(item_ids(results["keyword"]))
            hybrid = results["hybrid"]
            assert set(hybrid["semanticIds"]) == set(item_ids(hybrid)) - keyword_ids, (query_id, hybrid)

        for mode, count in totals.items():
            print(f"{group} {mode} Recall@{TOP_K}={count}/{expected_total} "
                  f"total={elapsed_totals[mode]:.1f} ms", flush=True)
        return totals, expected_total

    literal, literal_total = run_group("literal", LITERAL_QUERIES)
    paraphrases, _ = run_group("paraphrased", PARAPHRASED_QUERIES)
    assert literal["keyword"] == literal["hybrid"] == literal_total, literal
    assert paraphrases["hybrid"] >= 4 and paraphrases["hybrid"] > paraphrases["keyword"], paraphrases


def exercise(linux):
    helpers = runpy.run_path(str(Path(__file__).with_name("search-smoke.py")))
    api, login, publish, approve = (helpers[name] for name in ("api", "login", "publish", "approve"))
    wait_for = helpers["wait_for"]
    guest = helpers["client"]()
    admin, _ = login("admin", "ADMIN")
    recruiter, company_id = login("qinghe.hr", "RECRUITER")
    other_recruiter, other_company_id = login("xinghe.hr", "RECRUITER")
    assert company_id and other_company_id and company_id != other_company_id
    company = next(row for row in api(admin, "/workspace")["companies"] if row["id"] == other_company_id)
    assert company["status"] == "ACTIVE", company

    marker = secrets.token_hex(6)
    fields = {"city": "虚构云杉市", "category": f"语义评测-{marker}"}
    other_fields = {"city": "虚构银杏市", "category": f"语义对照-{marker}"}
    filters = fields | {"company_id": company_id}
    other_filters = other_fields | {"company_id": other_company_id}
    source = "elasticsearch" if linux else "database"
    semantic_source = "elasticsearch" if linux else "local"

    def search(query, mode, **selection):
        result = api(guest, "/jobs/search?" + urlencode({"q": query, "mode": mode, **selection}))
        assert result["mode"] == mode, result
        assert result["semanticSource"] in {"disabled", "local", "elasticsearch", "unavailable"}, result
        ids = item_ids(result)
        assert len(set(ids)) == len(ids) and all(job["status"] == "OPEN" for job in result["items"]), result
        added = result["semanticIds"]
        assert isinstance(added, list) and len(set(added)) == len(added) and set(added) <= set(ids), result
        if mode == "keyword" or result["semanticSource"] in {"disabled", "unavailable"}:
            assert not added, result
        if mode == "keyword":
            assert result["semanticSource"] == "disabled", result
        return result

    def close(session, job_id):
        result = api(session, "/actions/jobStatus", {"id": job_id, "status": "CLOSED"})
        assert result["ok"], (job_id, result)

    def change_other_company(status, reason):
        result = api(admin, "/actions/companyStatus", {
            "id": other_company_id, "status": status, "reason": reason,
        })
        assert result["ok"], result

    def restore_other_company():
        nonlocal other_recruiter
        change_other_company(company["status"], company.get("reason") or "")
        # Disabling the company revokes its recruiters' active sessions.
        other_recruiter, _ = login("xinghe.hr", "RECRUITER")

    _, page_literal, _ = LITERAL_QUERIES[0]
    _, page_query, _ = PARAPHRASED_QUERIES[0]
    _, report_literal, _ = LITERAL_QUERIES[1]
    _, report_query, _ = PARAPHRASED_QUERIES[1]
    _, last_query, last_relevant = PARAPHRASED_QUERIES[-1]
    wait_for(f"initial {source} keyword search", lambda: search(page_literal, "keyword", **filters)["source"] == source)

    with ExitStack() as cleanup:
        published = {}
        for label, job in JOBS.items():
            job_id = publish(recruiter, **job, **fields)
            published[label] = job_id
            cleanup.callback(close, recruiter, job_id)
        probe = publish(other_recruiter, **JOBS["J02"], **other_fields)
        cleanup.callback(lambda: close(other_recruiter, probe))

        for mode in ("keyword", "hybrid"):
            assert not item_ids(search(page_literal, mode, **filters)), "pending fixture job was public"
            assert not item_ids(search(page_query, mode, **filters)), "pending fixture job matched a paraphrase"
            assert not item_ids(search(report_literal, mode, **other_filters)), "pending control job was public"

        for job_id in [*published.values(), probe]:
            approve(admin, job_id)

        if linux:
            es, alias = helpers["es"], helpers["ALIAS"]
            mapping = es(alias + "/_mapping")
            assert len(mapping) == 1, mapping
            index, definition = next(iter(mapping.items()))
            assert definition["mappings"]["properties"]["embedding"]["type"] == "dense_vector", definition
            indexed_ids = set(published.values()) | {probe}

            def vectors_indexed():
                response = es(alias + "/_search", "POST", {
                    "_source": False,
                    "size": len(indexed_ids),
                    "query": {"bool": {"filter": [
                        {"ids": {"values": [str(job_id) for job_id in sorted(indexed_ids)]}},
                        {"exists": {"field": "embedding"}},
                    ]}},
                })
                return {int(hit["_id"]) for hit in response["hits"]["hits"]} == indexed_ids

            wait_for("vectors for all public fixture jobs", vectors_indexed, timeout=60)

        def fixture_ready():
            result = search(last_query, "hybrid", **filters)
            return (result["source"] == source and result["semanticSource"] == semantic_source
                    and {published[label] for label in last_relevant} <= set(item_ids(result)[:TOP_K]))

        wait_for(f"the final paraphrase to match using {semantic_source}", fixture_ready, timeout=60)
        evaluate(search, published, filters, source, semantic_source)
        assert not item_ids(search("上天摘星星", "hybrid", **filters))
        assert not item_ids(search("Java 页面性能优化", "hybrid", **filters))
        assert search("Java", "hybrid", **filters)["semanticSource"] == "disabled"
        assert not search(page_literal, "hybrid", **filters)["semanticIds"]
        for key, value in (("district", "虚构区"), ("channel", "校园招聘"),
                           ("education", "博士"), ("experience", "十年以上")):
            assert not item_ids(search(page_query, "hybrid", **filters, **{key: value})), key

        report_id = published["J02"]
        for mode in ("keyword", "hybrid"):
            assert {report_id, probe} <= set(item_ids(search(report_literal, mode)))
            for name, value in filters.items():
                result = search(report_literal, mode, **{name: value})
                assert report_id in item_ids(result) and probe not in item_ids(result), (name, result)
                assert all(row[name] == value for row in result["items"]), (name, result)

        # This query can reach the control only through the semantic branch.
        control = search(report_query, "hybrid", **other_filters)
        assert control["semanticSource"] == semantic_source and probe in control["semanticIds"], control
        assert probe not in item_ids(search(report_query, "hybrid", **filters)), "semantic recall bypassed filters"
        assert published["J01"] in search(page_query, "hybrid", **filters)["semanticIds"]
        print("PASS pending jobs, independent filters, and semantic-only result metadata", flush=True)

        with ExitStack() as restore:
            if linux:
                settings = f"/{index}/_settings"
                restore.callback(es, settings, "PUT", {"index.blocks.write": False})
                es(settings, "PUT", {"index.blocks.write": True})

            closed_id = published["J01"]
            close(recruiter, closed_id)
            restore.callback(restore_other_company)
            change_other_company("DISABLED", "虚构职位语义检索验收")
            if linux:
                document = helpers["document"]
                assert document(closed_id) and document(probe), "expected stale Elasticsearch documents"

            for literal, paraphrase, selection, hidden_id in (
                (page_literal, page_query, filters, closed_id),
                (report_literal, report_query, other_filters, probe),
            ):
                keyword = search(literal, "keyword", **selection)
                assert keyword["source"] == source and hidden_id not in item_ids(keyword), keyword
                hybrid = search(paraphrase, "hybrid", **selection)
                assert hybrid["source"] == source, hybrid
                if linux or hidden_id == closed_id:
                    assert hybrid["semanticSource"] == semantic_source, hybrid
                assert hidden_id not in item_ids(hybrid), hybrid

        print("PASS immediate filtering for closed jobs and disabled companies", flush=True)

        if linux:
            compose = helpers["compose"]
            # Compare against a fresh query that has not populated an embedding cache.
            outage_query = "景观植物养护"
            baseline = search(outage_query, "keyword", **filters)
            assert item_ids(baseline) == [published["J07"]] and baseline["source"] == source, baseline
            try:
                compose("stop", "-t", "10", "ai")
                keyword = search(outage_query, "keyword", **filters)
                assert keyword == baseline, keyword
                fallback = search(outage_query, "hybrid", **filters)
                assert fallback["source"] == source and fallback["semanticSource"] == "unavailable", fallback
                assert item_ids(fallback) == item_ids(baseline), fallback
                replay = publish(recruiter, **JOBS["J01"], **fields)
                cleanup.callback(close, recruiter, replay)
                approve(admin, replay)
                wait_for("keyword indexing while AI is stopped",
                         lambda: replay in item_ids(search(page_literal, "keyword", **filters)))
            finally:
                compose("start", "ai")

                def semantic_recovered():
                    result = search(outage_query, "hybrid", **filters)
                    return (result["source"] == source and result["semanticSource"] == semantic_source
                            and published["J07"] in item_ids(result))

                wait_for("automatic Elasticsearch semantic recovery after AI restart", semantic_recovered)
            wait_for("backfill job published while AI was stopped",
                     lambda: replay in search(page_query, "hybrid", **filters)["semanticIds"], timeout=60)
            print("PASS keyword fallback with AI stopped and automatic semantic recovery", flush=True)


def main():
    linux = (sys.platform == "linux" and os.getenv("GITHUB_ACTIONS") == "true"
             and os.getenv("RUNNER_OS") == "Linux")
    windows = sys.platform == "win32" and os.getenv("ZHIPING_SEMANTIC_FIXTURE") == "1"
    if not (linux or windows):
        raise SystemExit("Use disposable Linux Actions or set ZHIPING_SEMANTIC_FIXTURE=1 on an isolated Windows copy.")
    exercise(linux)


if __name__ == "__main__":
    main()
