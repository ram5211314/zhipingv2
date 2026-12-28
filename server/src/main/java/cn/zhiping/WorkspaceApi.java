package cn.zhiping;

import cn.zhiping.fairs.core.FairStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static cn.zhiping.ApiSupport.*;
import static cn.zhiping.RecruitmentApi.requireRole;

@RestController
@RequestMapping(path = "/api", headers = "X-Zhiping-Request=web")
class WorkspaceApi {
    private static final Set<String> CANDIDATE_ACTIONS = Set.of(
            "favorite", "history", "follow", "profile", "report");
    private static final Set<String> RECRUITER_ACTIONS = Set.of(
            "approval", "approve", "jobStatus", "editJob", "interview", "cancelInterview", "note");
    private final RecruitmentApi recruitment;
    private final ApiSupport store;
    private final StaffWorkspace staff;
    private final ObjectMapper mapper;

    private final NotificationClient notifications;
    private final DirectoryClient directory;
    private final ResumeReader resumes;
    private final FairService fairs;

    WorkspaceApi(RecruitmentApi recruitment, ApiSupport store, StaffWorkspace staff, ObjectMapper mapper,
                 NotificationClient notifications, DirectoryClient directory, ResumeReader resumes, FairService fairs) {
        this.fairs = fairs;
        this.resumes = resumes;
        this.directory = directory;
        this.notifications = notifications;
        this.recruitment = recruitment;
        this.store = store;
        this.staff = staff;
        this.mapper = mapper;
    }

    @GetMapping("/workspace")
    Map<String, Object> workspace(HttpServletRequest request, @RequestParam(defaultValue = "") String from,
                                  @RequestParam(defaultValue = "") String to) {
        var account = recruitment.optionalUser(request);
        var result = new LinkedHashMap<String, Object>();
        var settings = store.db.queryForList("select data from platform_settings where id=1", String.class);
        if (!settings.isEmpty()) {
            var publicFields = store.payload(settings.getFirst());
            publicFields.keySet().retainAll(Set.of("name", "contact", "announcement", "defaultCity"));
            result.put("platform", publicFields);
        }
        var permissions = account != null && "ADMIN".equals(account.role())
                ? recruitment.permissions(account) : List.<String>of();
        boolean manageCompanies = permissions.contains("companies");
        var listings = manageCompanies ? null : directory.listings();
        result.put("companies", listings == null ? companies(manageCompanies) : listings);
        result.put("companySource", listings == null ? "database" : "companies-service");
        boolean manageFairs = permissions.contains("fairs");
        var viewer = account != null && (manageFairs || "CANDIDATE".equals(account.role()))
                ? fairActor(request, account, manageFairs) : null;
        var events = fairs.list(viewer);
        result.put("fairs", events.value());
        result.put("fairSource", events.source());
        if (account == null) {
            if (recruitment.demoLoginEnabled()) result.put("demoLogin", AccessMode.DEMO_PASSWORD);
            return result;
        }
        result.put("identitySource", request.getAttribute("identitySource"));
        var history = notifications.history(account.id());
        result.put("noticeSource", history == null ? "database" : "notifications-service");
        result.put("notices", history == null ? notices(account.id()) : history);
        switch (account.role()) {
            case "CANDIDATE" -> candidateWorkspace(account, result);
            case "RECRUITER" -> {
                result.put("messages", messages(account));
                staff.recruiterWorkspace(account, result);
            }
            case "ADMIN" -> staff.adminWorkspace(result, permissions, from, to);
            default -> throw fail(HttpStatus.FORBIDDEN, "未知账号角色");
        }
        return result;
    }

    @PostMapping(path = "/actions/{type}", consumes = "application/json")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, Object> action(@PathVariable String type, @RequestBody Map<String, Object> body,
                               HttpServletRequest request) {
        var account = recruitment.user(request);
        if (CANDIDATE_ACTIONS.contains(type)) {
            requireRole(account, "CANDIDATE");
            return candidateAction(account, type, body);
        }
        if (RECRUITER_ACTIONS.contains(type)) {
            requireRole(account, "RECRUITER");
            recruitment.lockCompany(account);
            if ("editJob".equals(type)) {
                return recruitment.editJob(id(body.get("id")), jobInput(body), account);
            }
            return staff.recruiterAction(account, type, body);
        }
        return switch (type) {
            case "message" -> sendMessage(account, body);
            case "read", "readAll" -> markRead(account, type, body);
            default -> staff.adminAction(account, type, body);
        };
    }

    private RecruitmentApi.JobInput jobInput(Map<String, Object> body) {
        try {
            return mapper.convertValue(body, RecruitmentApi.JobInput.class);
        } catch (IllegalArgumentException e) {
            throw fail(HttpStatus.BAD_REQUEST, "职位信息格式无效");
        }
    }

    private List<Map<String, Object>> companies(boolean manage) {
        String columns = "id,name,industry,mark,intro,address,size,status";
        String filter = manage ? "" : " where status='ACTIVE'";
        return store.rows("select " + columns + (manage ? ",reason,created_at" : ",'' as reason")
                + " from companies" + filter + " order by id");
    }

    private FairStore.Actor fairActor(HttpServletRequest request, RecruitmentApi.User account, boolean manage) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("accountVersion") instanceof Long version)) {
            throw fail(HttpStatus.UNAUTHORIZED, "请重新登录");
        }
        return new FairStore.Actor(account.id(), version, manage);
    }

    // Do not hold a transaction or account lock open across the network call.
    @PostMapping(path = "/actions/join", consumes = "application/json")
    Map<String, Object> register(@RequestBody Map<String, Object> body, HttpServletRequest request,
                                 HttpServletResponse response) {
        var actor = fairActor(request, recruitment.role(request, "CANDIDATE"), false);
        var reply = fairs.join(new FairStore.Registration(actor, id(body.get("id"))));
        response.setHeader("X-Fair-Source", reply.source());
        return ok(reply.value().id());
    }

    @PostMapping(path = "/actions/fair", consumes = "application/json")
    Map<String, Object> saveFair(@RequestBody Map<String, Object> body, HttpServletRequest request,
                                HttpServletResponse response) {
        var actor = fairActor(request, recruitment.permission(request, "fairs"), true);
        List<Long> companies = null;
        if (body.containsKey("company_ids")) {
            if (!(body.get("company_ids") instanceof List<?> ids) || ids.size() > 100) {
                throw fail(HttpStatus.BAD_REQUEST, "企业列表格式无效或超过 100 家");
            }
            companies = ids.stream().map(ApiSupport::id).toList();
        }
        var save = new FairStore.Save(actor, UUID.randomUUID(), body.get("id") == null ? null : id(body.get("id")),
                body.containsKey("title") ? required(body.get("title"), 120, "招聘会名称") : null,
                body.containsKey("place") ? required(body.get("place"), 240, "招聘会地点") : null,
                body.get("time") == null ? null : time(body.get("time")),
                body.containsKey("status") ? required(body.get("status"), 20, "招聘会状态") : null, companies);
        var reply = fairs.save(save);
        response.setHeader("X-Fair-Source", reply.source());
        return ok(reply.value().id());
    }

    private void candidateWorkspace(RecruitmentApi.User account, Map<String, Object> result) {
        result.put("favorites", savedJobs(account.id(), "favorite"));
        result.put("history", savedJobs(account.id(), "history"));
        result.put("follows", store.db.queryForList("""
                select f.company_id from company_follows f join companies c on c.id = f.company_id
                where f.candidate_id = ? and c.status = 'ACTIVE' order by f.company_id
                """, Long.class, account.id()));
        var profiles = store.db.queryForList("select data from candidate_profiles where candidate_id = ?",
                String.class, account.id());
        result.put("profile", profiles.isEmpty() ? Map.of() : store.payload(profiles.getFirst()));
        var files = resumes.files(account.id());
        result.put("files", files.value().stream().map(file -> file.view()).toList());
        result.put("resumeFilesSource", files.source());
        result.put("interviews", staff.interviews("a.candidate_id", account.id()));
        result.put("reports", staff.reports(account.id()));
        result.put("messages", messages(account));
    }

    private List<Long> savedJobs(long candidate, String kind) {
        return store.db.queryForList("""
                select a.job_id from candidate_jobs a join jobs j on j.id = a.job_id
                join companies c on c.id = j.company_id
                where a.candidate_id = ? and a.kind = ? and
                """ + RecruitmentApi.PUBLIC_JOB + " order by a.touched_at desc, a.job_id desc",
                Long.class, candidate, kind);
    }

    private List<Map<String, Object>> notices(long id) {
        return store.rows("""
                select id, content, created_at as "time", is_read as "read"
                from notices where account_id = ? order by id desc
                """, id);
    }

    private Map<String, Object> candidateAction(RecruitmentApi.User account, String type, Map<String, Object> body) {
        long candidate = account.id();
        store.one("select id from accounts where id = ? for update", candidate);
        switch (type) {
            case "favorite", "history" -> {
                long job = id(body.get("id"));
                recruitment.requirePublicJob(job);
                if ("history".equals(type)) {
                    store.db.update("""
                            insert into candidate_jobs (candidate_id,job_id,kind,touched_at)
                            values (?,?,?,current_timestamp) on duplicate key update touched_at=values(touched_at)
                            """, candidate, job, type);
                } else if (store.db.update("delete from candidate_jobs where candidate_id=? and job_id=? and kind=?",
                        candidate, job, type) == 0) {
                    store.db.update("insert into candidate_jobs (candidate_id,job_id,kind) values (?,?,?)",
                            candidate, job, type);
                }
                return ok(job);
            }
            case "follow" -> {
                long company = id(body.get("id"));
                store.one("select id from companies where id=? and status='ACTIVE'", company);
                if (store.db.update("delete from company_follows where candidate_id=? and company_id=?", candidate, company) == 0) {
                    store.db.update("insert into company_follows (candidate_id,company_id) values (?,?)", candidate, company);
                }
                return ok(company);
            }
            case "profile" -> store.db.update("""
                    insert into candidate_profiles (candidate_id,data) values (?,?) on duplicate key update data=values(data)
                    """,
                    candidate, store.json(body));
            case "report" -> {
                long job = id(body.get("job_id"));
                recruitment.requirePublicJob(job);
                long report = store.insert("""
                        insert into reports (candidate_id,job_id,title,content) values (?,?,?,?)
                        """, candidate, job, required(body.get("title"), 120, "举报标题"),
                        required(body.get("content"), 3000, "举报内容"));
                store.notice(candidate, "已收到你的举报，处理结果将在通知中显示");
                return ok(report);
            }
            default -> throw fail(HttpStatus.NOT_FOUND, "操作不存在");
        }
        return ok();
    }

    private List<Map<String, Object>> messages(RecruitmentApi.User account) {
        boolean recruiter = "RECRUITER".equals(account.role());
        return store.rows("""
                select m.id,m.job_id,m.candidate_id,j.company_id,m.sender_id,s.display_name as sender,
                    j.title,co.name as company,c.display_name as candidate,m.content,m.sent_at as "time",
                    m.is_read as "read",v.version as shared_version,
                    case when ? then v.content else null end as shared_resume
                from messages m join jobs j on j.id=m.job_id join companies co on co.id=j.company_id
                join accounts c on c.id=m.candidate_id join accounts s on s.id=m.sender_id
                left join resume_shares r on r.candidate_id=m.candidate_id and r.job_id=m.job_id
                left join resume_versions v on v.candidate_id=r.candidate_id and v.version=r.version
                where
                """ + (recruiter ? " j.company_id=?" : " m.candidate_id=?") + " order by m.id",
                recruiter, recruiter ? account.companyId() : account.id());
    }

    private Map<String, Object> sendMessage(RecruitmentApi.User account, Map<String, Object> body) {
        String content = required(body.get("content"), 3000, "消息");
        long jobId = id(body.get("job_id"));
        boolean recruiter = "RECRUITER".equals(account.role());
        if (!recruiter) {
            requireRole(account, "CANDIDATE");
        }
        long candidateId = recruiter ? id(body.get("candidate_id")) : account.id();
        if (recruiter) {
            recruitment.lockCompany(account);
            store.one("select id from jobs where id=? and company_id=?", jobId, account.companyId());
            store.one("select id from accounts where id=? and role='CANDIDATE' and status='ACTIVE'", candidateId);
        } else {
            var job = store.one("""
                    select j.status,c.status as company_status from jobs j join companies c on c.id=j.company_id
                    where j.id=?
                    """, jobId);
            if (!"ACTIVE".equals(job.get("company_status"))) {
                throw fail(HttpStatus.CONFLICT, "该企业暂不可沟通");
            }
            if (!"OPEN".equals(job.get("status")) && !knownConversation(jobId, candidateId)) {
                throw fail(HttpStatus.NOT_FOUND, "该职位暂不可沟通");
            }
        }
        if (recruiter && !knownConversation(jobId, candidateId)) {
            throw fail(HttpStatus.NOT_FOUND, "找不到该会话");
        }
        if (!recruiter && Boolean.TRUE.equals(body.get("share_resume"))) {
            var resume = store.one("select version from resumes where candidate_id=? for update", candidateId);
            long version = ((Number) resume.get("version")).longValue();
            if (body.get("version") != null && id(body.get("version")) != version) {
                throw fail(HttpStatus.CONFLICT, "简历已更新，请重新预览后分享");
            }
            store.db.update("""
                    insert into resume_shares (candidate_id,job_id,version) values (?,?,?)
                    on duplicate key update version=values(version)
                    """, candidateId, jobId, version);
        }
        long message = store.insert("""
                insert into messages (job_id,candidate_id,sender_id,content) values (?,?,?,?)
                """, jobId, candidateId, account.id(), content);
        return ok(message);
    }

    private boolean knownConversation(long jobId, long candidateId) {
        return Boolean.TRUE.equals(store.db.queryForObject("""
                select exists (select 1 from messages where job_id=? and candidate_id=?)
                    or exists (select 1 from applications where job_id=? and candidate_id=?)
                """, Boolean.class, jobId, candidateId, jobId, candidateId));
    }

    private Map<String, Object> markRead(RecruitmentApi.User account, String type, Map<String, Object> body) {
        var db = store.db;
        boolean recruiter = "RECRUITER".equals(account.role());
        if (recruiter) {
            recruitment.lockCompany(account);
        }
        if ("readAll".equals(type)) {
            // Keep the combined chat and notification update in one local transaction.
            db.update("update notices set is_read=true where account_id=?", account.id());
            if (recruiter) {
                db.update("""
                        update messages set is_read=true where sender_id=candidate_id and
                        job_id in (select id from jobs where company_id=?)
                        """, account.companyId());
            } else if ("CANDIDATE".equals(account.role())) {
                db.update("update messages set is_read=true where candidate_id=? and sender_id<>candidate_id", account.id());
            }
            return ok();
        }
        if (body.get("job_id") == null && body.get("id") != null) {
            long noticeId = id(body.get("id"));
            if (!notifications.markRead(account.id(), noticeId)) {
                db.update("update notices set is_read=true where account_id=? and id=?", account.id(), noticeId);
            }
            return ok();
        }
        long job = id(body.get("job_id"));
        if (recruiter) {
            store.one("select id from jobs where id=? and company_id=?", job, account.companyId());
            db.update("update messages set is_read=true where job_id=? and candidate_id=? and sender_id=candidate_id",
                    job, id(body.get("candidate_id")));
        } else {
            requireRole(account, "CANDIDATE");
            db.update("update messages set is_read=true where job_id=? and candidate_id=? and sender_id<>candidate_id",
                    job, account.id());
        }
        return ok();
    }
}
