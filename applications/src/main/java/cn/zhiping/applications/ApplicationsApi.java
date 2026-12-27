package cn.zhiping.applications;

import cn.zhiping.applications.core.ApplicationCommands;
import cn.zhiping.applications.core.ApplicationQueries;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ApplicationsApi {
    private final ApplicationQueries reads;
    private final ApplicationCommands writes;

    ApplicationsApi(JdbcTemplate db, PlatformTransactionManager manager) {
        reads = new ApplicationQueries(db);
        writes = new ApplicationCommands(db, manager, true, true);
    }

    @GetMapping("/health")
    ResponseEntity<Map<String, String>> health() {
        try {
            reads.candidates(0);
            reads.applicants(0, "", null);
            return ResponseEntity.ok(Map.of("status", "UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(503).body(Map.of("status", "DOWN"));
        }
    }

    @GetMapping("/internal/applications/candidates/{owner}")
    List<ApplicationQueries.Candidate> candidates(@PathVariable long owner) {
        return reads.candidates(positive(owner));
    }

    @GetMapping("/internal/applications/companies/{company}")
    List<ApplicationQueries.Applicant> applicants(@PathVariable long company,
            @RequestParam(defaultValue = "") String status, @RequestParam(required = false) Long jobId) {
        if (!status.isEmpty() && !ApplicationCommands.STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "投递状态无效");
        }
        if (jobId != null) positive(jobId);
        return reads.applicants(positive(company), status, jobId);
    }

    @PostMapping("/internal/applications/submit")
    ApplicationCommands.Result submit(@RequestBody ApplicationCommands.Submission submission) {
        return writes.submit(submission);
    }

    @PostMapping("/internal/applications/advance")
    ApplicationCommands.Result advance(@RequestBody ApplicationCommands.Progress progress) {
        return writes.advance(progress);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> rejected(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason()));
    }

    private long positive(long id) {
        if (id <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "编号无效");
        return id;
    }
}
