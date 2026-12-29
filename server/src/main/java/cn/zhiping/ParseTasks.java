package cn.zhiping;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongFunction;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("kafka")
class ParseTasks {
    private static final int MAX_ATTEMPTS = 3;
    private static final long PUBLISH_LEASE = Duration.ofSeconds(30).toMillis();
    private static final long DELIVERY_RECOVERY = Duration.ofMinutes(1).toMillis();
    private static final long RUN_LEASE = Duration.ofMinutes(2).toMillis();
    private static final long RESULT_LIFETIME = Duration.ofDays(1).toMillis();
    private static final String RETRY_ERROR = "暂时无法解析附件，请稍后重新提交";

    private final ApiSupport data;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;

    ParseTasks(ApiSupport data, PlatformTransactionManager manager, ObjectMapper mapper) {
        this.data = data;
        this.transactions = new TransactionTemplate(manager);
        this.mapper = mapper;
    }

    Map<String, Object> submit(long owner, long fileId) {
        return transactions.execute(tx -> {
            // Share the account lock with online resume edits and other submissions by this candidate.
            data.one("select id from accounts where id=? for update", owner);
            if (data.rows("select id from resume_files where id=? and candidate_id=?", fileId, owner).isEmpty()) {
                throw ApiSupport.fail(HttpStatus.NOT_FOUND, "找不到附件");
            }
            var versions = data.db.queryForList("select version from resumes where candidate_id=?", Long.class, owner);
            long version = versions.isEmpty() ? 0 : versions.getFirst();
            var existing = query("""
                    where candidate_id=? and file_id=? and base_version=? and status in ('QUEUED', 'RUNNING')
                    order by created_at desc, id desc limit 1
                    """, owner, fileId, version);
            if (!existing.isEmpty()) return view(existing.getFirst());

            String id = newToken();
            long now = System.currentTimeMillis();
            data.db.update("""
                    insert into resume_parse_tasks (id, candidate_id, file_id, base_version, status, available_at, created_at)
                    values (?,?,?,?,'QUEUED',?,?)
                    """, id, owner, fileId, version, now, now);
            data.db.update("insert into parse_request_traces(task_id,request_id) values (?,?)", id, HttpTrace.current());
            return view(owned(owner, id, false));
        });
    }

    Map<String, Object> read(long owner, String id) {
        return view(owned(owner, id, false));
    }

    Map<String, Object> latest(long owner, Long fileId) {
        String order = """
                 order by case when status in ('QUEUED', 'RUNNING') then 0 else 1 end,
                     created_at desc, id desc limit 1
                """;
        var recent = fileId == null ? query("where candidate_id=?" + order, owner)
                : query("where candidate_id=? and file_id=?" + order, owner, fileId);
        if (recent.isEmpty()) throw missingTask();
        var task = view(recent.getFirst());
        if (!List.of("QUEUED", "RUNNING", "SUCCEEDED", "FAILED").contains(task.get("status"))) {
            throw missingTask();
        }
        return task;
    }

    Map<String, Object> confirm(long owner, String id, LongFunction<Map<String, Object>> save) {
        return transactions.execute(tx -> {
            data.one("select id from accounts where id=? for update", owner);
            var task = activeResult(owner, id);
            var saved = save.apply(task.baseVersion());
            clearResult(id, "CONFIRMED");
            return saved;
        });
    }

    void discard(long owner, String id) {
        transactions.executeWithoutResult(tx -> {
            activeResult(owner, id);
            clearResult(id, "DISCARDED");
        });
    }

    private Task activeResult(long owner, String id) {
        var task = owned(owner, id, true);
        if (!"SUCCEEDED".equals(task.status()) || task.expiresAt() <= System.currentTimeMillis()) {
            throw ApiSupport.fail(HttpStatus.CONFLICT, "解析草稿暂不可用或已经处理");
        }
        return task;
    }

    private void clearResult(String id, String status) {
        data.db.update("update resume_parse_tasks set status=?, result_json=null where id=?", status, id);
    }

    private Task owned(long owner, String id, boolean lock) {
        if (!validId(id)) throw missingTask();
        var rows = query("where id=? and candidate_id=?" + (lock ? " for update" : ""), id, owner);
        if (rows.isEmpty()) throw missingTask();
        return rows.getFirst();
    }

    private static RuntimeException missingTask() {
        return ApiSupport.fail(HttpStatus.NOT_FOUND, "找不到该解析任务");
    }

    List<String> awaitingPublication(long now) {
        return data.db.queryForList("""
                select id from resume_parse_tasks
                where status='QUEUED' and available_at <= ?
                  and (publish_lease_until is null or publish_lease_until <= ?)
                  and (published_at is null or published_at <= ?)
                order by available_at, id limit 16
                """, String.class, now, now, now - DELIVERY_RECOVERY);
    }

    String claimPublication(String id, long now) {
        String token = newToken();
        int claimed = data.db.update("""
                update resume_parse_tasks set publish_token=?, publish_lease_until=?
                where id=? and status='QUEUED' and available_at <= ?
                  and (publish_lease_until is null or publish_lease_until <= ?)
                  and (published_at is null or published_at <= ?)
                """, token, now + PUBLISH_LEASE, id, now, now, now - DELIVERY_RECOVERY);
        return claimed == 1 ? token : null;
    }

    void markPublished(String id, String token) {
        data.db.update("""
                update resume_parse_tasks set published_at=?, publish_token=null, publish_lease_until=null
                where id=? and publish_token=?
                """, System.currentTimeMillis(), id, token);
    }

    Work claimWork(String id) {
        if (!validId(id)) return null;
        return transactions.execute(tx -> {
            long now = System.currentTimeMillis();
            String token = newToken();
            int claimed = data.db.update("""
                    update resume_parse_tasks set status='RUNNING', attempts=attempts+1, run_token=?, run_lease_until=?
                    where id=? and status='QUEUED' and available_at <= ? and attempts < ?
                    """, token, now + RUN_LEASE, id, now, MAX_ATTEMPTS);
            if (claimed == 0) return null;
            var task = query("where id=?", id).getFirst();
            var traces = data.db.queryForList("select request_id from parse_request_traces where task_id=?", String.class, id);
            return new Work(task.id(), task.owner(), task.fileId(), task.baseVersion(), task.attempts(), token,
                    traces.isEmpty() ? null : traces.getFirst());
        });
    }

    void succeed(Work work, JsonNode result) {
        data.db.update("""
                update resume_parse_tasks set status='SUCCEEDED', result_json=?, expires_at=?, error_message=null,
                    run_token=null, run_lease_until=null where id=? and status='RUNNING' and run_token=?
                """, result.toString(), System.currentTimeMillis() + RESULT_LIFETIME, work.id(), work.token());
    }

    void fail(Work work, boolean retryable, String message) {
        boolean retry = retryable && work.attempts() < MAX_ATTEMPTS;
        data.db.update("""
                update resume_parse_tasks set status=?, available_at=?, error_message=?,
                    run_token=null, run_lease_until=null, published_at=null, publish_token=null, publish_lease_until=null
                where id=? and status='RUNNING' and run_token=?
                """, retry ? "QUEUED" : "FAILED", System.currentTimeMillis() + retryDelay(work.attempts()),
                retry ? null : message, work.id(), work.token());
    }

    void recover(long now) {
        data.db.update("""
                update resume_parse_tasks set status='FAILED', error_message=?, run_token=null, run_lease_until=null
                where status='RUNNING' and run_lease_until <= ? and attempts >= ?
                """, RETRY_ERROR, now, MAX_ATTEMPTS);
        data.db.update("""
                update resume_parse_tasks set status='QUEUED', available_at=case when attempts=1 then ? else ? end,
                    run_token=null, run_lease_until=null, published_at=null, publish_token=null, publish_lease_until=null
                where status='RUNNING' and run_lease_until <= ? and attempts < ?
                """, now + retryDelay(1), now + retryDelay(2), now, MAX_ATTEMPTS);
        data.db.update("""
                update resume_parse_tasks set status='EXPIRED', result_json=null
                where status='SUCCEEDED' and expires_at <= ?
                """, now);
    }

    private static long retryDelay(int attempts) {
        return Duration.ofSeconds(2L * attempts).toMillis();
    }

    private List<Task> query(String where, Object... args) {
        return data.db.query("""
                select id, candidate_id, file_id, base_version, status, attempts, result_json, error_message, expires_at
                from resume_parse_tasks
                """ + where, this::toTask, args);
    }

    private Task toTask(ResultSet row, int index) throws SQLException {
        return new Task(row.getString("id"), row.getLong("candidate_id"), row.getLong("file_id"),
                row.getLong("base_version"), row.getString("status"), row.getInt("attempts"),
                row.getString("result_json"), row.getString("error_message"), row.getLong("expires_at"));
    }

    private Map<String, Object> view(Task task) {
        String status = task.status();
        ObjectNode result = null;
        if ("SUCCEEDED".equals(status)) {
            if (task.expiresAt() <= System.currentTimeMillis()) {
                status = "EXPIRED";
            } else {
                try {
                    result = (ObjectNode) mapper.readTree(task.result());
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("无法读取解析结果", e);
                }
                result.put("base_version", task.baseVersion());
                result.put("expires_at", Instant.ofEpochMilli(task.expiresAt()).toString());
            }
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("id", task.id());
        payload.put("file_id", task.fileId());
        payload.put("base_version", task.baseVersion());
        payload.put("status", status);
        payload.put("attempts", task.attempts());
        payload.put("result", result);
        payload.put("error", task.error());
        return payload;
    }

    private static String newToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[0-9a-f]{32}");
    }

    record Work(String id, long owner, long fileId, long baseVersion, int attempts, String token, String requestId) {}

    private record Task(String id, long owner, long fileId, long baseVersion, String status, int attempts,
                        String result, String error, long expiresAt) {}
}
