package cn.zhiping;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import static cn.zhiping.ApiSupport.*;

@Component
class StaffWorkspace {
    private static final Map<String, String> ACTION_PERMISSIONS = Map.of(
            "userStatus", "users", "companyStatus", "companies", "member", "organization", "fair", "fairs",
            "resolve", "reports", "settings", "system");
    private static final Set<String> ACCOUNT_STATUSES = Set.of("ACTIVE", "DISABLED");
    private static final Set<String> COMPANY_STATUSES = Set.of("ACTIVE", "DISABLED", "PENDING", "DECLINED");
    private static final List<String> METRICS = List.of("users", "companies", "jobs", "applications");
    private static final String METRIC_ROWS = """
            select 'users' as metric, created_at as recorded_at from accounts where ?
            union all select 'companies', created_at from companies where ? and status='ACTIVE'
            union all select 'jobs', j.created_at from jobs j join companies c on c.id=j.company_id
                where ? and j.status='OPEN' and c.status='ACTIVE'
            union all select 'applications', applied_at from applications where ?
            """;
    private final RecruitmentApi recruitment;
    private final ApiSupport store;

    StaffWorkspace(RecruitmentApi recruitment, ApiSupport store) {
        this.recruitment = recruitment;
        this.store = store;
    }

    void recruiterWorkspace(RecruitmentApi.User account, Map<String, Object> result) {
        result.put("interviews", interviews("j.company_id", account.companyId()));
        result.put("approvals", store.rows("""
                select id,title,department,headcount as "count",reason,status,note,created_at,reviewed_at,
                    requester_id,reviewer_id from hiring_approvals where company_id=? order by id desc
                """, account.companyId()));
        result.put("notes", store.rows("""
                select n.application_id,n.content from recruiter_notes n join applications a on a.id=n.application_id
                join jobs j on j.id=a.job_id where j.company_id=?
                """, account.companyId()));
    }

    List<Map<String, Object>> interviews(String ownerColumn, long ownerId) {
        return store.rows("""
                select i.id,i.application_id,j.title,a.candidate_id,c.display_name as candidate,j.company_id,
                    co.name as company,i.starts_at as "time",i.place,i.note,i.status
                from interviews i join applications a on a.id=i.application_id join jobs j on j.id=a.job_id
                join companies co on co.id=j.company_id join accounts c on c.id=a.candidate_id
                where
                """ + " " + ownerColumn + "=? order by i.starts_at,i.id", ownerId);
    }

    List<Map<String, Object>> reports(Long candidateId) {
        String select = """
                select r.id,r.job_id,r.title,r.content,r.status,r.result,r.created_at,j.title as job_title
                """;
        String joins = """
                from reports r left join jobs j on j.id=r.job_id join accounts a on a.id=r.candidate_id
                """;
        if (candidateId != null) {
            return store.rows(select + joins + " where r.candidate_id=? order by r.id desc", candidateId);
        }
        return store.rows(select + ",r.candidate_id,a.display_name as candidate " + joins + " order by r.id desc");
    }

    void adminWorkspace(Map<String, Object> result, List<String> permissions, String from, String to) {
        result.put("permissions", permissions);
        result.put("stats", stats(permissions, from, to));
        if (permissions.contains("users") || permissions.contains("organization")) {
            var users = store.rows("""
                    select id,display_name as name,username,role,company_id,status,department,permissions,created_at
                    from accounts order by id
                    """);
            for (var user : users) {
                Object value = user.get("permissions");
                user.put("permissions", value == null && !"ADMIN".equals(user.get("role"))
                        ? List.of() : store.permissions((String) value));
            }
            result.put("users", users);
        }
        if (permissions.contains("reports")) {
            result.put("reports", reports(null));
        }
        if (permissions.contains("system")) {
            result.put("logs", store.rows("""
                    select l.id,a.display_name as actor,l.action,l.target,l.created_at as "time",l.result
                    from audit_logs l join accounts a on a.id=l.account_id order by l.id desc
                    """));
            var settings = store.db.queryForList("select data from platform_settings where id = 1", String.class);
            result.put("settings", settings.isEmpty() ? Map.of() : store.payload(settings.getFirst()));
        }
    }

    private Map<String, Object> stats(List<String> permissions, String from, String to) {
        LocalDate end = to.isBlank() ? LocalDate.now() : date(to);
        LocalDate start = from.isBlank() ? end.minusDays(29) : date(from);
        if (start.isAfter(end) || end.isAfter(start.plusDays(366))) {
            throw fail(HttpStatus.BAD_REQUEST, "统计日期范围无效");
        }
        var buckets = new LinkedHashMap<LocalDate, Map<String, Object>>();
        for (LocalDate day = start; !day.isAfter(end); day = day.plusDays(1)) {
            var row = emptyMetrics();
            row.put("date", day.toString());
            buckets.put(day, row);
        }
        boolean users = permissions.contains("users");
        boolean companies = permissions.contains("companies");
        boolean jobs = permissions.contains("jobs");
        var result = emptyMetrics();
        store.db.query("""
                select metric, cast(recorded_at as date) as metric_date, count(*) as total from (
                """ + METRIC_ROWS + """
                ) metric_rows where recorded_at >= ? and recorded_at < ?
                group by metric, cast(recorded_at as date)
                """, (org.springframework.jdbc.core.RowCallbackHandler) row -> {
            String metric = row.getString("metric");
            var bucket = buckets.get(row.getObject("metric_date", LocalDate.class));
            long total = row.getLong("total");
            bucket.put(metric, total);
            result.put(metric, ((Number) result.get(metric)).longValue() + total);
        }, users, companies, jobs, jobs, start.atStartOfDay(), end.plusDays(1).atStartOfDay());
        if (from.isBlank() && to.isBlank()) {
            store.db.query("select metric, count(*) as total from (" + METRIC_ROWS + ") metric_rows group by metric",
                    (org.springframework.jdbc.core.RowCallbackHandler) row ->
                            result.put(row.getString("metric"), row.getLong("total")),
                    users, companies, jobs, jobs);
        }
        buckets.values().forEach(row -> row.put("count", row.get("applications")));
        result.put("trend", new ArrayList<>(buckets.values()));
        return result;
    }

    private Map<String, Object> emptyMetrics() {
        var values = new LinkedHashMap<String, Object>();
        METRICS.forEach(metric -> values.put(metric, 0L));
        return values;
    }

    Map<String, Object> recruiterAction(RecruitmentApi.User account, String type, Map<String, Object> body) {
        var db = store.db;
        switch (type) {
            case "approval" -> {
                long count = id(body.get("count"));
                if (count > 999) throw fail(HttpStatus.BAD_REQUEST, "招聘人数不能超过 999 人");
                long id = store.insert("""
                        insert into hiring_approvals (company_id,requester_id,title,department,headcount,reason)
                        values (?,?,?,?,?,?)
                        """, account.companyId(), account.id(), required(body.get("title"), 80, "职位名称"),
                        required(body.get("department"), 80, "部门"), count, required(body.get("reason"), 1000, "申请理由"));
                store.audit(account.id(), "提交用人申请", id);
                return ok(id);
            }
            case "approve" -> {
                long id = id(body.get("id"));
                store.one("select id from hiring_approvals where id=? and company_id=?", id, account.companyId());
                String status = options(body.get("status"), Set.of("APPROVED", "DECLINED"), "审批结论");
                String note = "DECLINED".equals(status) ? required(body.get("note"), 500, "驳回理由")
                        : optional(body.get("note"), 500, "审批意见");
                int changed = db.update("""
                        update hiring_approvals set status=?,note=?,reviewer_id=?,reviewed_at=current_timestamp
                        where id=? and status='PENDING'
                        """, status, note, account.id(), id);
                if (changed == 0) throw fail(HttpStatus.CONFLICT, "该申请状态已更新，请刷新后查看");
                store.audit(account.id(), "用人审批：" + status, id);
                return ok(id);
            }
            case "jobStatus" -> {
                long id = id(body.get("id"));
                var job = store.one("select status from jobs where id=? and company_id=? for update", id, account.companyId());
                String status = options(body.get("status"), Set.of("CLOSED", "PENDING"), "职位状态");
                if (status.equals(job.get("status"))) return ok(id);
                if ("PENDING".equals(status) && !Set.of("CLOSED", "DECLINED").contains(job.get("status"))) {
                    throw fail(HttpStatus.CONFLICT, "当前状态无法重新提交审核");
                }
                db.update("""
                        update jobs set status=?, review_note=case when ?='PENDING' then '' else review_note end,
                            updated_at=current_timestamp where id=?
                        """, status, status, id);
                store.audit(account.id(), "更新职位状态：" + status, id);
                return ok(id);
            }
            case "interview" -> { return schedule(account, body); }
            case "cancelInterview" -> { return cancel(account, id(body.get("id"))); }
            case "note" -> {
                long id = id(body.get("application_id"));
                recruitment.ownApplication(account, id, true);
                db.update("insert into recruiter_notes (application_id,content) values (?,?) on duplicate key update content=values(content)",
                        id, optional(body.get("content"), 2000, "内部备注"));
                store.audit(account.id(), "更新候选人备注", id);
                return ok(id);
            }
            default -> throw fail(HttpStatus.NOT_FOUND, "该操作不存在");
        }
    }

    private Map<String, Object> schedule(RecruitmentApi.User account, Map<String, Object> body) {
        long appId = id(body.get("application_id"));
        long interviewId = body.get("id") == null ? 0 : id(body.get("id"));
        Object candidate = recruitment.ownApplication(account, appId, false).get("candidate_id");
        store.one("select id from accounts where id=? for update", candidate);
        var record = recruitment.ownApplication(account, appId, true);
        var starts = time(body.get("time"));
        String place = required(body.get("place"), 240, "面试地点");
        String note = optional(body.get("note"), 500, "面试说明");
        String status = (String) record.get("status");
        if (!Set.of("SUBMITTED", "VIEWED", "INTERVIEW").contains(status)) {
            throw fail(HttpStatus.CONFLICT, "该投递无法预约面试");
        }
        if (interviewId != 0) {
            var interview = store.one("select status from interviews where id=? and application_id=? for update",
                    interviewId, appId);
            if (!"SCHEDULED".equals(interview.get("status"))) throw fail(HttpStatus.CONFLICT, "此面试已取消");
        }
        var count = store.db.queryForObject("""
                select count(*) from interviews i join applications a on a.id=i.application_id
                join jobs j on j.id=a.job_id where i.status='SCHEDULED' and i.id<>?
                and ((a.id=?) or ((a.candidate_id=? or j.company_id=?) and i.starts_at>? and i.starts_at<?))
                """, Long.class, interviewId, appId, candidate, account.companyId(), starts.minusHours(1), starts.plusHours(1));
        if (count > 0) {
            throw fail(HttpStatus.CONFLICT, "该候选人或企业在相近时段已有面试，请改期或选择其他时间");
        }
        if ("SUBMITTED".equals(status)) {
            recruitment.transition(account, record, "VIEWED");
            record.put("status", "VIEWED");
        }
        recruitment.transition(account, record, "INTERVIEW");
        boolean reschedule = interviewId != 0;
        if (reschedule) {
            store.db.update("update interviews set starts_at=?,place=?,note=? where id=?",
                    starts, place, note, interviewId);
        } else {
            interviewId = store.insert("insert into interviews (application_id,starts_at,place,note) values (?,?,?,?)",
                    appId, starts, place, note);
        }
        String event = reschedule ? "面试已改期" : "面试已安排";
        recruitment.event(appId, "INTERVIEW", event + "：" + starts.toString().replace('T', ' '));
        store.notice(((Number) candidate).longValue(), "「" + record.get("title") + "」" + event);
        store.audit(account.id(), event, interviewId);
        return ok(interviewId);
    }

    private Map<String, Object> cancel(RecruitmentApi.User account, long id) {
        var interview = store.one("""
                select i.application_id,i.status from interviews i join applications a on a.id=i.application_id
                join jobs j on j.id=a.job_id where i.id=? and j.company_id=? for update
                """, id, account.companyId());
        if ("CANCELLED".equals(interview.get("status"))) return ok(id);
        long applicationId = ((Number) interview.get("application_id")).longValue();
        var record = recruitment.ownApplication(account, applicationId, true);
        store.db.update("update interviews set status='CANCELLED' where id=?", id);
        recruitment.event(applicationId, (String) record.get("status"), "面试已取消");
        store.notice(((Number) record.get("candidate_id")).longValue(), "「" + record.get("title") + "」面试已取消");
        store.audit(account.id(), "取消面试", id);
        return ok(id);
    }

    Map<String, Object> adminAction(RecruitmentApi.User account, String type, Map<String, Object> body) {
        String permission = ACTION_PERMISSIONS.get(type);
        if (permission == null) throw fail(HttpStatus.NOT_FOUND, "该操作不存在");
        if (Set.of("member", "userStatus").contains(type)) {
            store.one("select id from organization_guard where id=1 for update");
        }
        recruitment.requirePermission(account, permission);
        switch (type) {
            case "userStatus" -> { return userStatus(account, body); }
            case "member" -> { return member(account, body); }
            case "fair" -> { return fair(account, body); }
            case "companyStatus" -> {
                long id = id(body.get("id"));
                String status = options(body.get("status"), COMPANY_STATUSES, "企业状态");
                String reason = status.equals("ACTIVE") || status.equals("PENDING")
                        ? optional(body.get("reason"), 500, "认证意见") : required(body.get("reason"), 500, "处置原因");
                store.one("select id from companies where id=? for update", id);
                store.db.update("update companies set status=?,reason=? where id=?", status, reason, id);
                store.audit(account.id(), "更新企业状态：" + status, id);
                return ok(id);
            }
            case "resolve" -> {
                long id = id(body.get("id"));
                String result = required(body.get("result"), 1000, "处理结论");
                var report = store.one("select candidate_id,status from reports where id=? for update", id);
                if (!"PENDING".equals(report.get("status"))) throw fail(HttpStatus.CONFLICT, "该举报已处理");
                store.db.update("update reports set status='RESOLVED',result=? where id=?", result, id);
                store.notice(((Number) report.get("candidate_id")).longValue(), "你的举报已处理，可在个人记录中查看结果");
                store.audit(account.id(), "处理举报", id);
                return ok(id);
            }
            case "settings" -> {
                var fields = Map.of("name", 100, "contact", 200, "defaultCity", 50, "announcement", 1000, "configNote", 1000);
                var settings = new LinkedHashMap<String, String>();
                fields.forEach((key, size) -> settings.put(key, optional(body.get(key), size, "平台信息")));
                store.db.update("insert into platform_settings (id,data) values (1,?) on duplicate key update data=values(data)", store.json(settings));
                store.audit(account.id(), "更新平台设置", "平台设置");
                return ok();
            }
            default -> throw fail(HttpStatus.NOT_FOUND, "该操作不存在");
        }
    }

    private Map<String, Object> userStatus(RecruitmentApi.User actor, Map<String, Object> body) {
        long id = id(body.get("id"));
        String status = options(body.get("status"), ACCOUNT_STATUSES, "账号状态");
        String reason = optional(body.get("reason"), 500, "处置原因");
        var user = store.one("select role,status,permissions from accounts where id=? for update", id);
        if (status.equals(user.get("status"))) return ok(id);
        if ("ADMIN".equals(user.get("role"))) {
            if (!recruitment.permissions(actor).containsAll(store.permissions((String) user.get("permissions")))) {
                throw fail(HttpStatus.FORBIDDEN, "无法变更拥有更高权限的管理员");
            }
            if ("DISABLED".equals(status)) requireOrganizer(id);
        }
        store.db.update("update accounts set status=?,reason=?,session_version=session_version+1 where id=?", status, reason, id);
        store.audit(actor.id(), "更新账号状态：" + status, id);
        return ok(id);
    }

    private Map<String, Object> member(RecruitmentApi.User actor, Map<String, Object> body) {
        long id = id(body.get("id"));
        String department = optional(body.get("department"), 80, "部门");
        if (!(body.get("permissions") instanceof List<?> requested)
                || !requested.stream().allMatch(ADMIN_PERMISSIONS::contains)) {
            throw fail(HttpStatus.BAD_REQUEST, "权限列表无效");
        }
        List<?> permissions = requested.stream().distinct().toList();
        var user = store.one("select role,status,permissions from accounts where id=? for update", id);
        boolean admin = "ADMIN".equals(user.get("role"));
        if ((!admin && !permissions.isEmpty()) || !recruitment.permissions(actor).containsAll(permissions)
                || (admin && !recruitment.permissions(actor).containsAll(store.permissions((String) user.get("permissions"))))) {
            throw fail(HttpStatus.FORBIDDEN, "无法分配该权限");
        }
        if (admin && "ACTIVE".equals(user.get("status")) && !permissions.contains("organization")) requireOrganizer(id);
        store.db.update("update accounts set department=?,permissions=? where id=?", department, store.json(permissions), id);
        store.audit(actor.id(), "更新组织权限", id);
        return ok(id);
    }

    private void requireOrganizer(long excludingId) {
        boolean someoneElse = store.db.queryForList("""
                select permissions from accounts where role='ADMIN' and status='ACTIVE' and id<>?
                """, String.class, excludingId).stream().anyMatch(p -> store.permissions(p).contains("organization"));
        if (!someoneElse) throw fail(HttpStatus.CONFLICT, "必须保留一位启用且能够管理组织权限的管理员");
    }

    private Map<String, Object> fair(RecruitmentApi.User actor, Map<String, Object> body) {
        long id = body.get("id") == null ? 0 : id(body.get("id"));
        Map<String, Object> current = id == 0 ? Map.of() : store.one("""
                select title,place,event_time as "time",status from fairs where id=? for update
                """, id);
        String title = required(body.getOrDefault("title", current.get("title")), 120, "招聘会名称");
        String place = required(body.getOrDefault("place", current.get("place")), 240, "招聘会地点");
        var eventTime = body.get("time") == null && current.get("time") instanceof java.time.LocalDateTime oldTime
                ? oldTime : time(body.get("time"));
        String status = options(body.getOrDefault("status", current.get("status")),
                Set.of("DRAFT", "OPEN", "CLOSED"), "招聘会状态");
        if (("CLOSED".equals(current.get("status")) && !"CLOSED".equals(status))
                || ("OPEN".equals(current.get("status")) && "DRAFT".equals(status))) {
            throw fail(HttpStatus.CONFLICT, "当前招聘会状态不能回退");
        }
        if (id == 0) {
            id = store.insert("insert into fairs (title,place,event_time,status) values (?,?,?,?)", title, place, eventTime, status);
        } else {
            store.db.update("update fairs set title=?,place=?,event_time=?,status=? where id=?", title, place, eventTime, status, id);
        }
        if (body.get("company_ids") instanceof List<?> companies) {
            if (companies.size() > 100) throw fail(HttpStatus.BAD_REQUEST, "企业数量超过上限");
            var companyIds = new LinkedHashSet<Long>();
            for (Object company : companies) companyIds.add(id(company));
            store.db.update("delete from fair_companies where fair_id=?", id);
            for (long company : companyIds) {
                store.one("select id from companies where id=?", company);
                store.db.update("insert into fair_companies (fair_id,company_id) values (?,?)", id, company);
            }
        } else if (body.containsKey("company_ids")) {
            throw fail(HttpStatus.BAD_REQUEST, "企业列表格式无效");
        }
        store.audit(actor.id(), "保存招聘会：" + status, id);
        return ok(id);
    }
}
