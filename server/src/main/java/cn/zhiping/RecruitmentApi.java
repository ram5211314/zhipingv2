package cn.zhiping;

import cn.zhiping.applications.core.ApplicationCommands;
import cn.zhiping.jobs.core.JobQuery;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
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
    private static final Set<String> CHANNELS = Set.of("社会招聘", "校园招聘", "海外招聘");
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder;
    private final ApiSupport store;
    private final JobSearch jobSearch;
    private final ApplicationAvailability availability;
    private final JobCatalog catalog;
    private final ResumeReader resumes;
    private final ApplicationService applications;
    private final JobIndexSync jobIndexSync;
    private final DirectoryClient directory;
    private final String dummyHash;
    private final AccessMode access;
    private final java.util.Optional<LoginLimit> limit;

    RecruitmentApi(JdbcTemplate db, BCryptPasswordEncoder encoder, ApiSupport store, ApplicationAvailability availability,
                   java.util.Optional<LoginLimit> limit, JobSearch jobSearch, JobIndexSync jobIndexSync,
                   DirectoryClient directory, JobCatalog catalog, ResumeReader resumes, ApplicationService applications,
                   AccessMode access) {
        this.access = access;
        this.applications = applications;
        this.availability = availability;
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

    boolean demoLoginEnabled() {
        return !access.controlled();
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
                || login == null || !access.allowed(username) || !"ACTIVE".equals(login.status())) {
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
        ensureReady();
        var result = catalog.query(new JobQuery(optional(q, 160, "搜索词"), city, experience, education,
                district, category, channel, companyId, null));
        response.setHeader("X-Job-Source", result.source());
        return result.items();
    }

    @GetMapping("/jobs/search")
    JobSearch.Result searchJobs(@RequestParam(defaultValue = "") String q,
                               @RequestParam(defaultValue = "keyword") String mode,
                               @RequestParam(defaultValue = "") String city,
                               @RequestParam(defaultValue = "") String experience,
                               @RequestParam(defaultValue = "") String education,
                               @RequestParam(defaultValue = "") String district,
                               @RequestParam(defaultValue = "") String category,
                               @RequestParam(defaultValue = "") String channel,
                               @RequestParam(name = "company_id", required = false) Long companyId,
                               HttpServletResponse response) {
        ensureReady();
        var result = jobSearch.search(optional(q, 160, "搜索词"),
                options(mode, Set.of("keyword", "hybrid"), "检索方式"),
                new JobQuery(null, city, experience, education, district, category, channel, companyId, null));
        response.setHeader("X-Job-Source", result.catalogSource());
        return result;
    }

    private void ensureReady() {
        if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) {
            throw fail(HttpStatus.SERVICE_UNAVAILABLE, "职位目录正在初始化，请稍后重试");
        }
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
        if (body.expectedAccountId() != null && body.expectedAccountId() != account.id()) {
            throw fail(HttpStatus.CONFLICT, "登录账号已变化，请重新打开简历");
        }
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

    private ApplicationCommands.Actor actor(User account, HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("accountVersion") instanceof Long version)) {
            throw fail(HttpStatus.UNAUTHORIZED, "请重新登录");
        }
        return new ApplicationCommands.Actor(account.id(), version, account.companyId());
    }

    @PostMapping(path = "/jobs/{jobId}/applications", consumes = "application/json")
    ApplicationCommands.Result apply(@PathVariable long jobId, @RequestBody(required = false) Submission body,
                                      HttpServletRequest request, HttpServletResponse response) {
        var account = role(request, "CANDIDATE");
        var command = new ApplicationCommands.Submission(actor(account, request), jobId,
                body == null ? null : body.file_id(), body == null ? null : body.content(),
                body == null ? null : body.version());
        var result = applications.submit(command);
        response.setHeader("X-Application-Source", result.source());
        return result.value();
    }

    @GetMapping("/applications")
    List<Map<String, Object>> applications(HttpServletRequest request, HttpServletResponse response) {
        var result = applications.candidates(role(request, "CANDIDATE").id());
        response.setHeader("X-Application-Source", result.source());
        return result.value();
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
    List<Map<String, Object>> applicants(HttpServletRequest request, HttpServletResponse response,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(name = "job_id", required = false) Long jobId) {
        var account = role(request, "RECRUITER");
        var result = applications.applicants(account.companyId(), status, jobId);
        response.setHeader("X-Application-Source", result.source());
        var rows = result.value();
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
    Map<String, Object> advance(@PathVariable long id, @RequestBody Change body, HttpServletRequest request,
                                HttpServletResponse response) {
        var account = role(request, "RECRUITER");
        var result = applications.advance(new ApplicationCommands.Progress(actor(account, request),
                id, required(body.status(), 20, "状态")));
        response.setHeader("X-Application-Source", result.source());
        return Map.of("status", result.value().status());
    }

    void transition(User account, Map<String, Object> application, String next) {
        applications.interviewTransaction().transition(account.id(), application, next);
    }

    void event(long id, String status, String note) {
        applications.interviewTransaction().event(id, status, note);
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

    private String scope(User user) {
        return (access.controlled() ? "https/" : "") + user.role() + "/" + user.companyId();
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
    record Resume(String content, Long version, Long expectedAccountId) {}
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
