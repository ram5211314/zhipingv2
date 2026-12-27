package cn.zhiping.resumes;

import cn.zhiping.resumes.core.ResumeQueries;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ResumesApi {
    private final ResumeQueries queries;

    ResumesApi(JdbcTemplate db) {
        queries = new ResumeQueries(db);
    }

    @GetMapping("/health")
    ResponseEntity<Map<String, String>> health() {
        try {
            // Verify all three projections without reading any candidate's data.
            queries.current(0);
            queries.files(0);
            queries.snapshots(0, List.of(0L));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("status", "UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "DOWN"));
        }
    }

    @GetMapping("/internal/resumes/{owner}")
    ResumeQueries.Current current(@PathVariable long owner) {
        return queries.current(positive(owner));
    }

    @GetMapping("/internal/resumes/{owner}/files")
    List<ResumeQueries.FileInfo> files(@PathVariable long owner) {
        return queries.files(positive(owner));
    }

    @PostMapping("/internal/resumes/companies/{company}/snapshots")
    List<ResumeQueries.Snapshot> snapshots(@PathVariable long company, @RequestBody List<Long> ids) {
        if (ids.size() > ResumeQueries.BATCH_SIZE || ids.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "投递编号列表无效");
        }
        return queries.snapshots(positive(company), ids);
    }

    private long positive(long id) {
        if (id <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "编号无效");
        return id;
    }
}
