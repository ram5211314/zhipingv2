package cn.zhiping.analytics;

import cn.zhiping.analytics.core.AnalyticsStatistics;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class AnalyticsApi {
    private final JdbcTemplate db;
    private final AnalyticsStatistics statistics;
    private final byte[] authorization;

    AnalyticsApi(JdbcTemplate db, @Value("${ZHIPING_ANALYTICS_TOKEN:}") String token) {
        if (token.isBlank()) {
            throw new IllegalStateException("ZHIPING_ANALYTICS_TOKEN is required");
        }
        this.db = db;
        statistics = new AnalyticsStatistics(db);
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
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

    @GetMapping("/internal/analytics/stats")
    ResponseEntity<Map<String, Object>> stats(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, defaultValue = "") String supplied,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate end,
            @RequestParam boolean allTime, @RequestParam boolean users,
            @RequestParam boolean companies, @RequestParam boolean jobs) {
        requireAuthorization(supplied);
        AnalyticsStatistics.Query query;
        try {
            query = new AnalyticsStatistics.Query(start, end, allTime, users, companies, jobs);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(statistics.read(query));
    }

    @GetMapping("/internal/analytics/recruiter")
    ResponseEntity<Map<String, Object>> recruiter(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, defaultValue = "") String supplied,
            @RequestParam long companyId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day) {
        requireAuthorization(supplied);
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(statistics.recruiter(companyId, day));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private void requireAuthorization(String supplied) {
        if (!MessageDigest.isEqual(authorization, supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }
}
