package cn.zhiping.users;

import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class UsersApi {
    private final JdbcTemplate db;

    UsersApi(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/health")
    ResponseEntity<Health> health() {
        try {
            db.queryForList("select id from accounts limit 1", Long.class);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Health("UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                    .body(new Health("DOWN"));
        }
    }

    @GetMapping("/internal/users/{id}")
    ResponseEntity<User> find(@PathVariable long id) {
        var users = db.query("""
                select id, display_name, role, company_id, status, session_version
                from accounts
                where id = ?
                """, (row, index) -> new User(row.getLong("id"), row.getString("display_name"),
                row.getString("role"), row.getObject("company_id", Long.class), row.getString("status"),
                row.getLong("session_version")), id);
        return users.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(users.getFirst());
    }

    record Health(String status) {}

    record User(long id, String name, String role, Long companyId, String status, long version) {}
}
