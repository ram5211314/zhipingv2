package cn.zhiping.notifications;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class NotificationsApi {
    private final JdbcTemplate db;

    NotificationsApi(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/health")
    ResponseEntity<Map<String, String>> health() {
        try {
            db.queryForObject("select 1", Integer.class);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("status", "UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "DOWN"));
        }
    }

    @PostMapping("/internal/notices/deliver/{taskId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void deliver(@PathVariable long taskId) {
        // The row lock serializes delivery and lets retries see the committed deletion.
        if (db.queryForList("select id from notice_tasks where id=? for update", Long.class, taskId).isEmpty()) {
            return;
        }
        db.update("""
                insert into notices (account_id,content,created_at)
                select account_id,content,created_at from notice_tasks where id=?
                """, taskId);
        db.update("delete from notice_tasks where id=?", taskId);
    }

    @GetMapping("/internal/notices/{accountId}")
    ResponseEntity<List<Map<String, Object>>> notices(@PathVariable long accountId) {
        var rows = db.queryForList("""
                select id, content, created_at as "time", is_read as "read"
                from notices where account_id=? order by id desc
                """, accountId);
        for (var row : rows) {
            // Match the existing workspace response's local datetime format.
            row.replaceAll((key, value) -> value instanceof Timestamp time ? time.toLocalDateTime() : value);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows);
    }

    @PostMapping("/internal/notices/{accountId}/read/{noticeId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void markRead(@PathVariable long accountId, @PathVariable long noticeId) {
        if (noticeId == 0) {
            db.update("update notices set is_read=true where account_id=?", accountId);
            return;
        }

        db.update("update notices set is_read=true where account_id=? and id=?", accountId, noticeId);
    }
}
