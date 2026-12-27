package cn.zhiping.jobs;

import cn.zhiping.jobs.core.JobQuery;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class JobsApi {
    private final JdbcTemplate db;

    JobsApi(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/health")
    ResponseEntity<Map<String, String>> health() {
        try {
            db.queryForList(JobQuery.PUBLIC_JOBS + " limit 0");
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("status", "UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "DOWN"));
        }
    }

    @PostMapping("/internal/jobs/query")
    List<Map<String, Object>> query(@RequestBody JobQuery query) {
        if (query.ids() != null && (query.ids().size() > JobQuery.BATCH_SIZE
                || query.ids().stream().anyMatch(id -> id == null || id <= 0))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "职位编号列表无效");
        }
        return query.read(db);
    }
}
