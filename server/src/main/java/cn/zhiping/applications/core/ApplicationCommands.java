package cn.zhiping.applications.core;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Used by both deployment modes. The database owns the retry boundary, including after a lost HTTP reply. */
public final class ApplicationCommands {
    public record Actor(long id, long sessionVersion, Long companyId) {}
    public record Submission(Actor actor, long jobId, Long fileId, String content, Long version) {}
    public record Progress(Actor actor, long applicationId, String status) {}
    public record Result(long id, String status) {}
    public static final Set<String> STATUSES = Set.of("SUBMITTED", "VIEWED", "INTERVIEW", "OFFER", "REJECTED");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String readLock;
    private final String noticeTable;

    public ApplicationCommands(JdbcTemplate db, PlatformTransactionManager manager, boolean mysql, boolean queued) {
        this.db = db;
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        readLock = mysql ? " for share" : " for update";
        noticeTable = queued ? "notice_tasks" : "notices";
    }

    private Map<String, Object> one(String sql, Object... args) {
        var rows = db.queryForList(sql, args);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该记录");
        return rows.getFirst();
    }

    private void verify(Actor actor, String role) {
        var accounts = db.queryForList("""
                select company_id from accounts
                where id=? and role=? and status='ACTIVE' and session_version=?
                """ + readLock, actor.id(), role, actor.sessionVersion());
        if (accounts.size() != 1 || !Objects.equals(accounts.getFirst().get("company_id"), actor.companyId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "登录身份已变更，请重新登录");
        }
    }

    private Result existing(long jobId, long owner) {
        var rows = db.query("select id,status from applications where job_id=? and candidate_id=?",
                (r, n) -> new Result(r.getLong("id"), r.getString("status")), jobId, owner);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public Result submit(Submission request) {
        if (request.actor() == null || request.actor().companyId() != null || request.jobId() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "投递身份或职位无效");
        }
        return tx.execute(transaction -> {
            long jobId = request.jobId();
            long owner = request.actor().id();
            long companyId = ((Number) one("select company_id from jobs where id=?", jobId).get("company_id")).longValue();
            var company = one("select status from companies where id=?" + readLock, companyId);
            var job = one("select title,status from jobs where id=? and company_id=?" + readLock, jobId, companyId);
            verify(request.actor(), "CANDIDATE");
            var previous = existing(jobId, owner);
            if (previous != null) return previous;
            if (!"OPEN".equals(job.get("status")) || !"ACTIVE".equals(company.get("status"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该职位已停止接受投递");
            }
            String snapshot;
            Long version = null;
            if (request.fileId() != null) {
                var file = one("select name from resume_files where id=? and candidate_id=?" + readLock,
                        request.fileId(), owner);
                snapshot = "附件简历：" + file.get("name");
            } else {
                var rows = db.queryForList("select content,version from resumes where candidate_id=?" + readLock, owner);
                if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "请先保存在线简历或选择附件");
                snapshot = (String) rows.getFirst().get("content");
                version = ((Number) rows.getFirst().get("version")).longValue();
                if ((request.version() != null && !version.equals(request.version()))
                        || (request.content() != null && !snapshot.equals(request.content().strip()))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "简历版本已更新，请重新预览后投递");
                }
            }

            long id;
            try {
                id = insert(owner, jobId, snapshot, version, request.fileId());
            } catch (DuplicateKeyException conflict) {
                // The unique (candidate_id, job_id) key serializes even simultaneous requests to different instances.
                var winner = existing(jobId, owner);
                if (winner == null) throw conflict;
                return winner;
            }
            event(id, "SUBMITTED", "简历已投递");
            notice(owner, "你已成功投递「" + job.get("title") + "」");
            db.update("""
                    insert into %s (account_id,content)
                    select id, ? from accounts where company_id=? and role='RECRUITER' and status='ACTIVE'
                    """.formatted(noticeTable), "「" + job.get("title") + "」收到一份新投递", companyId);
            return new Result(id, "SUBMITTED");
        });
    }

    private long insert(long owner, long jobId, String snapshot, Long version, Long fileId) {
        var keys = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    insert into applications (candidate_id,job_id,resume_snapshot,resume_version,resume_file_id,status)
                    values (?,?,?,?,?,'SUBMITTED')
                    """, new String[]{"id"});
            statement.setLong(1, owner);
            statement.setLong(2, jobId);
            statement.setString(3, snapshot);
            statement.setObject(4, version);
            statement.setObject(5, fileId);
            return statement;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    public Result advance(Progress request) {
        var actor = request.actor();
        if (actor == null || actor.companyId() == null || request.status() == null || request.applicationId() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "投递进度请求无效");
        }
        return tx.execute(transaction -> {
            var company = one("select status from companies where id=?" + readLock, actor.companyId());
            if (!"ACTIVE".equals(company.get("status"))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "企业尚未通过认证或已停用");
            }
            verify(actor, "RECRUITER");
            var application = one("""
                    select a.id,a.status,a.candidate_id,(select j.title from jobs j where j.id=a.job_id) as title
                    from applications a where a.id=? and exists(
                        select 1 from jobs j where j.id=a.job_id and j.company_id=?
                    ) for update
                    """, request.applicationId(), actor.companyId());
            if ("INTERVIEW".equals(request.status()) && !"INTERVIEW".equals(application.get("status"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请通过安排面试进入面试阶段");
            }
            transition(actor.id(), application, request.status());
            return new Result(request.applicationId(), request.status());
        });
    }

    // Scheduling uses the same state machine inside the interview transaction.
    public void transition(long actorId, Map<String, Object> application, String next) {
        String current = (String) application.get("status");
        if (current.equals(next)) return;
        var allowed = switch (current) {
            case "SUBMITTED" -> Set.of("VIEWED", "REJECTED");
            case "VIEWED" -> Set.of("INTERVIEW", "REJECTED");
            case "INTERVIEW" -> Set.of("OFFER", "REJECTED");
            default -> Set.of();
        };
        if (!allowed.contains(next)) throw new ResponseStatusException(HttpStatus.CONFLICT, "当前阶段不能变更为该状态");
        long id = ((Number) application.get("id")).longValue();
        long candidateId = ((Number) application.get("candidate_id")).longValue();
        int changed = db.update("update applications set status=?, updated_at=current_timestamp where id=? and status=?",
                next, id, current);
        if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "投递状态已变化，请刷新");
        String description = switch (next) {
            case "VIEWED" -> "招聘方已查看简历";
            case "INTERVIEW" -> "招聘方邀请你面试";
            case "OFFER" -> "招聘方已发出录用通知";
            case "REJECTED" -> "本次投递已结束";
            default -> throw new IllegalStateException("未知投递状态");
        };
        event(id, next, description);
        notice(candidateId, "「" + application.get("title") + "」" + description);
        db.update("insert into audit_logs (account_id,action,target) values (?,?,?)", actorId, "更新投递进度", Long.toString(id));
    }

    public void event(long id, String status, String note) {
        db.update("insert into application_events (application_id,status,note) values (?,?,?)", id, status, note);
    }

    private void notice(long recipient, String content) {
        db.update("insert into " + noticeTable + " (account_id,content) values (?,?)", recipient, content);
    }
}
