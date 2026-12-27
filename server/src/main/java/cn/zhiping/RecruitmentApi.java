package cn.zhiping;

import cn.zhiping.jobs.core.JobQuery;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static cn.zhiping.ApiSupport.*;

@RestController
@RequestMapping(path = "/api", headers = "X-Zhiping-Request=web")
class RecruitmentApi {
    static final String JOBS = """
            select j.id, j.title, j.salary, j.city, j.experience, j.education, j.skills, j.description,
                j.requirements, j.status, j.review_note, j.updated_at, j.created_at, j.company_id, j.district,
                j.address, j.category, j.channel, j.approval_id, c.name as company, c.industry, c.mark
            from jobs j join companies c on c.id = j.company_id
            """;
    static final String PUBLIC_JOB = JobQuery.VISIBLE;
    static final String APPLICANT = """
            select a.id, a.status, a.applied_at, a.updated_at, a.resume_version,
                a.resume_file_id as file_id, j.id as job_id, j.title, j.company_id,
                co.name as company, c.id as candidate_id, c.display_name as candidate
            from applications a join jobs j on j.id = a.job_id join accounts c on c.id = a.candidate_id
            join companies co on co.id = j.company_id and co.status = 'ACTIVE'
            """;
    private static final Set<String> CHANNELS = Set.of("社会招聘", "校园招聘", "海外招聘");
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder;
    private final ApiSupport store;
    private final JobSearch jobSearch;
    private final JobCatalog catalog;
    private final ResumeReader resumes;
    private final JobIndexSync jobIndexSync;
    private final DirectoryClient directory;
    private final String dummyHash;
    private final java.util.Optional<LoginLimit> limit;

    RecruitmentApi(JdbcTemplate db, BCryptPasswordEncoder encoder, ApiSupport store,
                   java.util.Optional<LoginLimit> limit, JobSearch jobSearch, JobIndexSync jobIndexSync,
                   DirectoryClient directory, JobCatalog catalog, ResumeReader resumes) {
        this.resumes = resumes;
        this.catalog = catalog;
        this.directory = directory;
        this.limit = limit;
        this.db = db;
        this.encoder = encoder;
        this.store = store;
        this.jobSearch = jobSearch;
        this.jobIndexSync = jobIndexSync;
        this.dummyHash = encoder.encode("no-account");
    }

    @GetMapping("/session")
    Map<String, Object> session(HttpServletRequest request) {
        return Map.of("user", user(request));
    }

    @PostMapping(path = "/session", consumes = "application/json")
    Map<String, Object> login(@RequestBody Credentials body, HttpServletRequest request) {
        String username = required(body.username(), 40, "账号");
        limit.ifPresent(guard -> guard.check(username));
        String password = body.password();
        if (password == null || password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw fail(HttpStatus.BAD_REQUEST, "密码格式无效");
        }
        var rows = db.query("""
                select id, display_name, role, company_id, password_hash, status, session_version
                from accounts where username = ?
                """, (row, n) -> new Login(new User(row.getLong("id"), row.getString("display_name"),
                row.getString("role"), row.getObject("company_id", Long.class)), row.getString("password_hash"),
                row.getString("status"), row.getLong("session_version")), username);
        var login = rows.isEmpty() ? null : rows.getFirst();
        if (!encoder.matches(password, login == null ? dummyHash : login.hash())
                || login == null || !"ACTIVE".equals(login.status())) {
            throw fail(HttpStatus.UNAUTHORIZED, "账号或密码不正确，或账号已停用");
        }
        if ("RECRUITER".equals(login.user().role())) requireActiveCompany(login.user().companyId());
        invalidate(request);
        var session = request.getSession();
        session.setAttribute("accountId", login.user().id());
        session.setAttribute("accountVersion", login.version());
        session.setAttribute("accountScope", scope(login.user()));
        return Map.of("user", login.user());
    }

    @DeleteMapping("/session")
    Map<String, Object> logout(HttpServletRequest request) {
        invalidate(request);
        return Map.of("success", true);
    }

    @GetMapping("/jobs")
    List<Map<String, Object>> jobs(@RequestParam(defaultValue = "") String q,
                                  @RequestParam(defaultValue = "") String city,
                                  @RequestParam(defaultValue = "") String experience,
                                  @RequestParam(defaultValue = "") String education,
                                  @RequestParam(defaultValue = "") String district,
                                  @RequestParam(defaultValue = "") String category,
                                  @RequestParam(defaultValue = "") String channel,
                                  @RequestParam(name = "company_id", required = false) Long companyId,
                                  HttpServletResponse response) {
        var result = catalog.query(new JobQuery(optional(q, 160, "搜索词"), city, experience, education,
                district, category, channel, companyId, null));
        response.setHeader("X-Job-Source", result.source());
        return result.items();
    }

    @GetMapping("/jobs/search")
    JobSearch.Result searchJobs(@RequestParam(defaultValue = "") String q,
                               @RequestParam(defaultValue = "") String city,
                               @RequestParam(defaultValue = "") String experience,
                               @RequestParam(defaultValue = "") String education,
                               @RequestParam(defaultValue = "") String district,
                               @RequestParam(defaultValue = "") String category,
                               @RequestParam(defaultValue = "") String channel,
                               @RequestParam(name = "company_id", required = false) Long companyId,
                               HttpServletResponse response) {
        var result = jobSearch.search(optional(q, 160, "搜索词"),
                new JobQuery(null, city, experience, education, district, category, channel, companyId, null));
        response.setHeader("X-Job-Source", result.catalogSource());
        return result;
    }

    @GetMapping("/jobs/{id}")
    Map<String, Object> job(@PathVariable long id, HttpServletResponse response) {
        if (id <= 0) throw fail(HttpStatus.NOT_FOUND, "找不到该记录");
        var result = catalog.query(JobQuery.detail(id));
        if (result.items().isEmpty()) throw fail(HttpStatus.NOT_FOUND, "找不到该记录");
        response.setHeader("X-Job-Source", result.source());
        return result.items().getFirst();
    }

    void requirePublicJob(long id) {
        // Keep validation for workspace writes in the caller's database transaction.
        store.one("select j.id from jobs j join companies c on c.id = j.company_id where j.id = ? and "
                + PUBLIC_JOB, id);
    }

    @GetMapping("/resume")
    Map<String, Object> resume(HttpServletRequest request, HttpServletResponse response) {
        var account = role(request, "CANDIDATE");
        var result = resumes.current(account.id());
        response.setHeader("X-Resume-Source", result.source());
        return result.value().view();
    }

    @PutMapping(path = "/resume", consumes = "application/json")
    @Transactional
    Map<String, Object> saveResume(@RequestBody Resume body, HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        String content = required(body.content(), 12000, "简历");
        store.one("select id from accounts where id = ? for update", account.id());
        var rows = db.queryForList("select version from resumes where candidate_id = ? for update", Long.class, account.id());
        long previous = rows.isEmpty() ? 0 : rows.getFirst();
        if (body.version() != null && body.version() != previous) {
            throw fail(HttpStatus.CONFLICT, "在线简历已有更新，请刷新后重新编辑");
        }
        long version = previous + 1;
        db.update("""
                insert into resumes (candidate_id, content, version, updated_at) values (?,?,?,current_timestamp) on duplicate key update content=values(content), version=values(version), updated_at=values(updated_at)
                """, account.id(), content, version);
        db.update("insert into resume_versions (candidate_id, version, content) values (?,?,?)",
                account.id(), version, content);
        return resumes.inTransaction(account.id()).view();
    }

    @PostMapping(path = "/jobs/{jobId}/applications", consumes = "application/json")
    @Transactional
    Map<String, Object> apply(@PathVariable long jobId, @RequestBody(required = false) Submission body,
                              HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        long companyId = ((Number) store.one("select company_id from jobs where id = ?", jobId).get("company_id")).longValue();
        var company = store.one("select status from companies where id = ? for update", companyId);
        var job = store.one("select title, status from jobs where id = ? for update", jobId);
        var existing = store.rows("select id, status from applications where job_id = ? and candidate_id = ? for update",
                jobId, account.id());
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        if (!"OPEN".equals(job.get("status")) || !"ACTIVE".equals(company.get("status"))) {
            throw fail(HttpStatus.CONFLICT, "该职位已停止接受投递");
        }
        Long fileId = body == null ? null : body.file_id();
        Long version = null;
        String snapshot;
        if (fileId != null) {
            var attachment = store.one("select name from resume_files where id = ? and candidate_id = ?",
                    fileId, account.id());
            snapshot = "附件简历：" + attachment.get("name");
        } else {
            var resumes = store.rows("select content, version from resumes where candidate_id = ? for update", account.id());
            if (resumes.isEmpty()) {
                throw fail(HttpStatus.CONFLICT, "请先保存在线简历或选择附件");
            }
            snapshot = (String) resumes.getFirst().get("content");
            version = ((Number) resumes.getFirst().get("version")).longValue();
            if (body != null && ((body.version() != null && !version.equals(body.version()))
                    || (body.content() != null && !snapshot.equals(body.content().strip())))) {
                throw fail(HttpStatus.CONFLICT, "简历版本已更新，请重新预览后投递");
            }
        }
        long id = store.insert("""
                insert into applications (candidate_id, job_id, resume_snapshot, resume_version, resume_file_id, status)
                values (?,?,?,?,?,'SUBMITTED')
                """, account.id(), jobId, snapshot, version, fileId);
        event(id, "SUBMITTED", "简历已投递");
        store.notice(account.id(), "你已成功投递「" + job.get("title") + "」");
        store.notifyCompany(companyId, "「" + job.get("title") + "」收到一份新投递");
        return Map.of("id", id, "status", "SUBMITTED");
    }

    @GetMapping("/applications")
    List<Map<String, Object>> applications(HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        var rows = store.rows("""
                select a.id, a.status, a.applied_at, a.updated_at, a.resume_version, a.resume_file_id as file_id,
                    j.id as job_id, j.company_id, j.title, j.salary, j.city, j.district, j.education, j.experience,
                    c.name as company, c.mark
                from applications a join jobs j on j.id = a.job_id join companies c on c.id = j.company_id
                where a.candidate_id = ? order by a.applied_at desc, a.id desc
                """, account.id());
        var events = store.rows("""
                select e.application_id, e.status, e.changed_at, e.note from application_events e
                join applications a on a.id = e.application_id where a.candidate_id = ? order by e.id
                """, account.id()).stream().collect(java.util.stream.Collectors.groupingBy(row -> row.get("application_id")));
        rows.forEach(row -> row.put("history", events.getOrDefault(row.get("id"), List.of())));
        return rows;
    }

    @GetMapping("/recruiter/jobs")
    List<Map<String, Object>> ownJobs(HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        var jobs = store.rows(JOBS + " where j.company_id = ? order by j.updated_at desc, j.id desc", account.companyId());
        var counts = db.query("""
                select a.job_id,count(*) as total from applications a join jobs j on j.id = a.job_id
                where j.company_id = ? group by a.job_id
                """, rs -> {
            var values = new java.util.HashMap<Long, Long>();
            while (rs.next()) values.put(rs.getLong("job_id"), rs.getLong("total"));
            return values;
        }, account.companyId());
        jobs.forEach(job -> job.put("applicant_count", counts.getOrDefault(job.get("id"), 0L)));
        return jobs;
    }

    @PostMapping(path = "/recruiter/jobs", consumes = "application/json")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, Object> publish(@RequestBody JobInput body, HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        lockCompany(account);
        Object[] fields = jobFields(body, account);
        Object[] args = java.util.Arrays.copyOf(fields, fields.length + 1);
        args[fields.length] = account.companyId();
        long id = store.insert("""
                insert into jobs (title,salary,city,experience,education,skills,description,requirements,
                    district,address,category,channel,approval_id,company_id,status)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING')
                """, args);
        store.audit(account.id(), "发布职位", id);
        return Map.of("id", id, "status", "PENDING");
    }

    Map<String, Object> editJob(long id, JobInput body, User account) {
        var job = store.one("select approval_id from jobs where id = ? and company_id = ? for update",
                id, account.companyId());
        if (body.approval_id() == null && job.get("approval_id") instanceof Number approval) {
            body = body.withApproval(approval.longValue());
        }
        Object[] fields = jobFields(body, account);
        Object[] args = java.util.Arrays.copyOf(fields, fields.length + 1);
        args[fields.length] = id;
        db.update("""
                update jobs set title=?,salary=?,city=?,experience=?,education=?,skills=?,description=?,requirements=?,
                    district=?,address=?,category=?,channel=?,approval_id=?,status='PENDING',review_note='',
                    updated_at=current_timestamp where id=?
                """, args);
        store.audit(account.id(), "编辑职位并提交复审", id);
        jobIndexSync.enqueue(id);
        return ok(id);
    }

    private Object[] jobFields(JobInput body, User account) {
        Long approval = body.approval_id();
        if (approval != null) {
            var record = store.one("select status from hiring_approvals where id = ? and company_id = ?",
                    approval, account.companyId());
            if (!"APPROVED".equals(record.get("status"))) {
                throw fail(HttpStatus.CONFLICT, "该用人申请尚未通过");
            }
        }
        String category = optional(body.category(), 40, "职位类别");
        String channel = body.channel() == null || body.channel().isBlank() ? "社会招聘"
                : options(body.channel(), CHANNELS, "招聘渠道");
        return new Object[]{
            required(body.title(), 80, "职位名称"), required(body.salary(), 30, "薪资"),
            required(body.city(), 30, "城市"), required(body.experience(), 40, "经验"),
            required(body.education(), 20, "学历"), required(body.skills(), 240, "技能"),
            required(body.description(), 4000, "职位描述"), required(body.requirements(), 4000, "任职要求"),
            optional(body.district(), 80, "所在区县"), optional(body.address(), 240, "详细地址"),
            category.isBlank() ? "互联网/技术" : category, channel, approval
        };
    }

    @GetMapping("/recruiter/applications")
    List<Map<String, Object>> applicants(HttpServletRequest request, HttpServletResponse response) {
        var account = role(request, "RECRUITER");
        var rows = store.rows(APPLICANT + " where j.company_id = ? order by a.applied_at desc, a.id desc",
                account.companyId());
        var snapshots = resumes.snapshots(account.companyId(), rows);
        for (var row : rows) {
            var snapshot = snapshots.value().get(((Number) row.get("id")).longValue());
            row.put("resume_snapshot", snapshot.content());
            row.put("file_name", snapshot.fileName());
        }
        response.setHeader("X-Resume-Source", snapshots.source());
        return rows;
    }

    @PatchMapping(path = "/recruiter/applications/{id}", consumes = "application/json")
    @Transactional
    Map<String, Object> advance(@PathVariable long id, @RequestBody Change body, HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        lockCompany(account);
        var application = ownApplication(account, id, true);
        String status = required(body.status(), 20, "状态");
        transition(account, application, status);
        return Map.of("status", status);
    }

    void transition(User account, Map<String, Object> application, String next) {
        String current = (String) application.get("status");
        if (current.equals(next)) {
            return;
        }
        var choices = switch (current) {
            case "SUBMITTED" -> Set.of("VIEWED", "REJECTED");
            case "VIEWED" -> Set.of("INTERVIEW", "REJECTED");
            case "INTERVIEW" -> Set.of("OFFER", "REJECTED");
            default -> Set.of();
        };
        if (!choices.contains(next)) {
            throw fail(HttpStatus.CONFLICT, "当前阶段不能变更为该状态");
        }
        long id = ((Number) application.get("id")).longValue();
        long candidateId = ((Number) application.get("candidate_id")).longValue();
        db.update("update applications set status=?, updated_at=current_timestamp where id=?", next, id);
        String description = switch (next) {
            case "VIEWED" -> "招聘方已查看简历";
            case "INTERVIEW" -> "招聘方邀请你面试";
            case "OFFER" -> "招聘方已发出录用通知";
            case "REJECTED" -> "本次投递已结束";
            default -> throw new IllegalStateException("未知投递状态");
        };
        event(id, next, description);
        store.notice(candidateId, "「" + application.get("title") + "」" + description);
        store.audit(account.id(), "更新投递进度", id);
    }

    void event(long id, String status, String note) {
        db.update("insert into application_events (application_id, status, note) values (?,?,?)", id, status, note);
    }

    Map<String, Object> ownApplication(User recruiter, long id, boolean lock) {
        return store.one("""
                select a.id,a.status,a.candidate_id,(select j.title from jobs j where j.id=a.job_id) as title
                from applications a where a.id=? and exists(
                    select 1 from jobs j where j.id=a.job_id and j.company_id=?
                )
                """ + (lock ? " for update" : ""), id, recruiter.companyId());
    }

    @GetMapping("/admin/jobs")
    List<Map<String, Object>> reviewQueue(HttpServletRequest request) {
        permission(request, "jobs");
        return store.rows(JOBS + " order by case when j.status = 'PENDING' then 0 else 1 end, j.updated_at desc");
    }

    @PatchMapping(path = "/admin/jobs/{id}", consumes = "application/json")
    @Transactional
    Map<String, Object> review(@PathVariable long id, @RequestBody Change body, HttpServletRequest request) {
        var account = permission(request, "jobs");
        String status = options(body.status(), Set.of("OPEN", "DECLINED"), "审核结论");
        String note = required(body.note(), 500, "审核意见");
        var job = store.one("select title,company_id from jobs where id = ?", id);
        var company = store.one("select status from companies where id = ? for update", job.get("company_id"));
        if ("OPEN".equals(status) && !"ACTIVE".equals(company.get("status"))) {
            throw fail(HttpStatus.CONFLICT, "企业未启用，无法公开职位");
        }
        var count = db.update("""
                update jobs set status = ?, review_note = ?, updated_at = current_timestamp where id = ? and status = 'PENDING'
                """, status, note, id);
        if (count == 0) {
            throw fail(HttpStatus.CONFLICT, "该职位已审核或状态已更新");
        }
        store.audit(account.id(), "审核职位：" + status, id);
        jobIndexSync.enqueue(id);
        store.notifyCompany(((Number) job.get("company_id")).longValue(),
                "「" + job.get("title") + "」已审核，详情可在职位管理中查看");
        return Map.of("status", status);
    }

    User optionalUser(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("accountId") instanceof Long accountId)) {
            return null;
        }
        var account = directory.account(accountId);
        request.setAttribute("identitySource", account == null ? "database" : "users-service");
        if (account == null) {
            var rows = db.query("""
                    select id,display_name,role,company_id,status,session_version from accounts where id = ?
                    """, (row, n) -> new DirectoryClient.Account(row.getLong("id"), row.getString("display_name"),
                    row.getString("role"), row.getObject("company_id", Long.class), row.getString("status"),
                    row.getLong("session_version")), accountId);
            account = rows.isEmpty() ? null : rows.getFirst();
        }
        if (account == null || !account.validFor(accountId) || !"ACTIVE".equals(account.status())) {
            invalidate(request);
            return null;
        }
        var user = new User(account.id(), account.name(), account.role(), account.companyId());
        if (!scope(user).equals(session.getAttribute("accountScope"))) {
            invalidate(request);
            return null;
        }
        if ("RECRUITER".equals(user.role()) && !companyActive(user.companyId())) {
            invalidate(request);
            throw fail(HttpStatus.FORBIDDEN, "企业尚未通过认证或已停用");
        }
        if (!account.version().equals(session.getAttribute("accountVersion"))) {
            invalidate(request);
            return null;
        }
        return user;
    }

    private static String scope(User user) {
        return user.role() + "/" + user.companyId();
    }

    private boolean companyActive(Long id) {
        if (id == null || id <= 0) return false;
        var company = directory.company(id);
        if (company != null) return "ACTIVE".equals(company.status());
        return db.queryForList("select status from companies where id=?", String.class, id).contains("ACTIVE");
    }

    private void requireActiveCompany(Long id) {
        if (!companyActive(id)) throw fail(HttpStatus.FORBIDDEN, "企业尚未通过认证或已停用");
    }

    private void invalidate(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    User user(HttpServletRequest request) {
        var account = optionalUser(request);
        if (account == null) {
            throw fail(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return account;
    }

    User role(HttpServletRequest request, String expectedRole) {
        var account = user(request);
        requireRole(account, expectedRole);
        return account;
    }

    static void requireRole(User account, String expectedRole) {
        if (!expectedRole.equals(account.role())) {
            throw fail(HttpStatus.FORBIDDEN, "当前账号无权进行该操作");
        }
    }

    void lockCompany(User recruiter) {
        // External lookups cannot replace the transaction's local company lock.
        var statuses = db.queryForList("select status from companies where id = ? for update",
                String.class, recruiter.companyId());
        if (statuses.isEmpty() || !"ACTIVE".equals(statuses.getFirst())) {
            throw fail(HttpStatus.FORBIDDEN, "企业尚未通过认证或已停用");
        }
    }

    User permission(HttpServletRequest request, String permission) {
        var account = role(request, "ADMIN");
        requirePermission(account, permission);
        return account;
    }

    List<String> permissions(User account) {
        return store.permissions((String) store.one("select permissions from accounts where id = ?", account.id()).get("permissions"));
    }

    void requirePermission(User account, String permission) {
        requireRole(account, "ADMIN");
        if (!permissions(account).contains(permission)) {
            throw fail(HttpStatus.FORBIDDEN, "当前账号缺少此项平台权限");
        }
    }

    record User(long id, String name, String role, Long companyId) {}
    private record Login(User user, String hash, String status, long version) {}
    record Credentials(String username, String password) {}
    record Resume(String content, Long version) {}
    record Submission(Long file_id, String content, Long version) {}
    record Change(String status, String note) {}
    record JobInput(String title, String salary, String city, String experience, String education,
                    String skills, String description, String requirements, String district, String address,
                    String category, String channel, Long approval_id) {
        JobInput withApproval(long approval) {
            return new JobInput(title, salary, city, experience, education, skills, description, requirements,
                    district, address, category, channel, approval);
        }
    }
}
