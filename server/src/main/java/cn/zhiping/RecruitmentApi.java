package cn.zhiping;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(path = "/api", headers = "X-Zhiping-Request=web")
class RecruitmentApi {
    private static final String JOB_COLUMNS = """
            j.id, j.title, j.salary, j.city, j.experience, j.education, j.skills, j.description, j.requirements,
            j.status, j.review_note, j.updated_at, c.name as company, c.industry, c.mark
            """;
    private static final String JOBS = "select " + JOB_COLUMNS + " from jobs j join companies c on c.id = j.company_id ";

    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder;
    private final String dummyHash;

    RecruitmentApi(JdbcTemplate db, BCryptPasswordEncoder encoder) {
        this.db = db;
        this.encoder = encoder;
        this.dummyHash = encoder.encode("no-account");
    }

    @GetMapping("/session")
    Map<String, Object> session(HttpServletRequest request) {
        return Map.of("user", user(request));
    }

    @PostMapping(path = "/session", consumes = "application/json")
    Map<String, Object> login(@RequestBody Credentials body, HttpServletRequest request) {
        var username = required(body.username(), 40, "账号");
        var password = required(body.password(), 72, "密码");
        var rows = db.query("""
                select id, display_name, role, company_id, password_hash from accounts where username = ?
                """, (row, n) -> new Login(new User(row.getLong("id"), row.getString("display_name"),
                row.getString("role"), row.getObject("company_id", Long.class)), row.getString("password_hash")), username);
        var login = rows.isEmpty() ? null : rows.getFirst();
        if (!encoder.matches(password, login == null ? dummyHash : login.hash()) || login == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "账号或密码不正确");
        }
        var oldSession = request.getSession(false);
        if (oldSession != null) {
            oldSession.invalidate();
        }
        request.getSession().setAttribute("account", login.user());
        return Map.of("user", login.user());
    }

    @DeleteMapping("/session")
    Map<String, Object> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return Map.of("success", true);
    }

    @GetMapping("/jobs")
    List<Map<String, Object>> jobs(@RequestParam(defaultValue = "") String q,
                                  @RequestParam(defaultValue = "") String city,
                                  @RequestParam(defaultValue = "") String experience) {
        var term = q.strip();
        return db.queryForList(JOBS + """
                where j.status = 'OPEN'
                  and (? = '' or locate(lower(?), lower(concat(j.title, ' ', c.name, ' ', j.skills))) > 0)
                  and (? = '' or j.city = ?)
                  and (? = '' or j.experience = ?)
                order by j.id
                limit 100
                """, term, term, city, city, experience, experience);
    }

    @GetMapping("/jobs/{id}")
    Map<String, Object> job(@PathVariable long id) {
        return one(JOBS + " where j.id = ? and j.status = 'OPEN'", id);
    }

    @GetMapping("/resume")
    Map<String, Object> resume(HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        var rows = db.queryForList("select content, updated_at from resumes where candidate_id = ?", account.id());
        return rows.isEmpty() ? Map.of("content", "") : rows.getFirst();
    }

    @PutMapping(path = "/resume", consumes = "application/json")
    @Transactional
    Map<String, Object> saveResume(@RequestBody Resume body, HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        var content = required(body.content(), 12000, "简历");
        var changed = db.update("update resumes set content = ?, updated_at = current_timestamp where candidate_id = ?",
                content, account.id());
        if (changed == 0) {
            db.update("insert into resumes (candidate_id, content) values (?, ?)", account.id(), content);
        }
        return Map.of("content", content);
    }

    @PostMapping(path = "/jobs/{jobId}/applications", consumes = "application/json")
    @Transactional
    Map<String, Object> apply(@PathVariable long jobId, HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        var job = one("select status from jobs where id = ? for update", jobId);
        var existing = db.queryForList("""
                select id, status from applications where job_id = ? and candidate_id = ?
                """, jobId, account.id());
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        if (!"OPEN".equals(job.get("status"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该职位已停止接受投递");
        }
        var resumes = db.queryForList("select content from resumes where candidate_id = ?", String.class, account.id());
        if (resumes.isEmpty() || resumes.getFirst().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先保存在线简历");
        }
        db.update("""
                insert into applications (candidate_id,job_id,resume_snapshot,status) values (?,?,?,'SUBMITTED')
                """, account.id(), jobId, resumes.getFirst());
        var saved = one("select id, status from applications where job_id = ? and candidate_id = ?", jobId, account.id());
        db.update("insert into application_events (application_id,status) values (?,'SUBMITTED')", saved.get("id"));
        return saved;
    }

    @GetMapping("/applications")
    List<Map<String, Object>> applications(HttpServletRequest request) {
        var account = role(request, "CANDIDATE");
        var rows = db.queryForList("""
                select a.id, a.status, a.applied_at, a.updated_at, j.title, j.salary, j.city, c.name as company, c.mark
                from applications a join jobs j on j.id = a.job_id join companies c on c.id = j.company_id
                where a.candidate_id = ? order by a.applied_at desc
                """, account.id());
        rows.forEach(row -> row.put("history", db.queryForList("""
                select status, changed_at from application_events where application_id = ? order by id
                """, row.get("id"))));
        return rows;
    }

    @GetMapping("/recruiter/jobs")
    List<Map<String, Object>> ownJobs(HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        return db.queryForList(JOBS + " where j.company_id = ? order by j.updated_at desc", account.companyId());
    }

    @PostMapping(path = "/recruiter/jobs", consumes = "application/json")
    Map<String, Object> publish(@RequestBody JobInput body, HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        db.update("""
                insert into jobs (company_id,title,salary,city,experience,education,skills,description,requirements,status)
                values (?,?,?,?,?,?,?,?,?,'PENDING')
                """, account.companyId(), required(body.title(), 80, "职位名称"), required(body.salary(), 30, "薪资"),
                required(body.city(), 30, "城市"), required(body.experience(), 40, "经验"),
                required(body.education(), 20, "学历"), required(body.skills(), 240, "技能"),
                required(body.description(), 4000, "职位描述"), required(body.requirements(), 4000, "任职要求"));
        return Map.of("status", "PENDING");
    }

    @GetMapping("/recruiter/applications")
    List<Map<String, Object>> applicants(HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        return db.queryForList("""
                select a.id, a.status, a.applied_at, a.resume_snapshot, j.title, c.display_name as candidate
                from applications a join jobs j on j.id = a.job_id join accounts c on c.id = a.candidate_id
                where j.company_id = ? order by a.applied_at desc
                """, account.companyId());
    }

    @PatchMapping(path = "/recruiter/applications/{id}", consumes = "application/json")
    @Transactional
    Map<String, Object> advance(@PathVariable long id, @RequestBody Change body, HttpServletRequest request) {
        var account = role(request, "RECRUITER");
        var next = required(body.status(), 20, "状态");
        var rows = db.queryForList("""
                select a.status from applications a
                where a.id = ? and a.job_id in (select j.id from jobs j where j.company_id = ?) for update
                """, String.class, id, account.companyId());
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该投递");
        }
        var current = rows.getFirst();
        if (current.equals(next)) {
            return Map.of("status", current);
        }
        var choices = switch (current) {
            case "SUBMITTED" -> Set.of("VIEWED", "REJECTED");
            case "VIEWED" -> Set.of("INTERVIEW", "REJECTED");
            case "INTERVIEW" -> Set.of("OFFER", "REJECTED");
            default -> Set.of();
        };
        if (!choices.contains(next)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前阶段不能变更为该状态");
        }
        db.update("update applications set status = ?, updated_at = current_timestamp where id = ?", next, id);
        db.update("insert into application_events (application_id,status) values (?,?)", id, next);
        return Map.of("status", next);
    }

    @GetMapping("/admin/jobs")
    List<Map<String, Object>> reviewQueue(HttpServletRequest request) {
        role(request, "ADMIN");
        return db.queryForList(JOBS + " order by case when status = 'PENDING' then 0 else 1 end, j.updated_at desc");
    }

    @PatchMapping(path = "/admin/jobs/{id}", consumes = "application/json")
    Map<String, Object> review(@PathVariable long id, @RequestBody Change body, HttpServletRequest request) {
        role(request, "ADMIN");
        var status = required(body.status(), 20, "审核结论");
        if (!Set.of("OPEN", "DECLINED").contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "审核结论无效");
        }
        var note = required(body.note(), 500, "审核意见");
        var count = db.update("""
                update jobs set status = ?, review_note = ?, updated_at = current_timestamp where id = ? and status = 'PENDING'
                """, status, note, id);
        if (count == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该职位已审核或不存在");
        }
        return Map.of("status", status);
    }

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ResponseEntity<Map<String, String>> error(ResponseStatusException error) {
        return org.springframework.http.ResponseEntity.status(error.getStatusCode())
                .body(Map.of("message", error.getReason() == null ? "操作失败" : error.getReason()));
    }

    private Map<String, Object> one(String sql, Object... params) {
        var rows = db.queryForList(sql, params);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该记录");
        }
        return rows.getFirst();
    }

    private User user(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("account") instanceof User account)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return account;
    }

    private User role(HttpServletRequest request, String expectedRole) {
        var account = user(request);
        if (!expectedRole.equals(account.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号无权进行该操作");
        }
        return account;
    }

    private String required(String value, int limit, String label) {
        if (value == null || value.isBlank() || value.length() > limit) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, label + "不能为空，且不能超过 " + limit + " 个字符");
        }
        return value.strip();
    }

    record User(long id, String name, String role, Long companyId) {}
    record Login(User user, String hash) {}
    record Credentials(String username, String password) {}
    record Resume(String content) {}
    record Change(String status, String note) {}
    record JobInput(String title, String salary, String city, String experience, String education,
                    String skills, String description, String requirements) {}
}
