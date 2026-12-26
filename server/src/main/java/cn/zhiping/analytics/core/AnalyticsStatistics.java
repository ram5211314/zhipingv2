package cn.zhiping.analytics.core;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

public final class AnalyticsStatistics {
    private static final List<String> METRICS = List.of("users", "companies", "jobs", "applications");
    private static final String METRIC_ROWS = """
            select 'users' as metric, created_at as recorded_at from accounts where ?
            union all select 'companies', created_at from companies where ? and status='ACTIVE'
            union all select 'jobs', j.created_at from jobs j join companies c on c.id=j.company_id
                where ? and j.status='OPEN' and c.status='ACTIVE'
            union all select 'applications', applied_at from applications where ?
            """;

    private final JdbcTemplate db;

    public AnalyticsStatistics(JdbcTemplate db) {
        this.db = db;
    }

    public record Query(LocalDate start, LocalDate end, boolean allTime, boolean users, boolean companies, boolean jobs) {
        public Query {
            long span = ChronoUnit.DAYS.between(start, end);
            if (span < 0 || span > 366 || end.equals(LocalDate.MAX)) {
                throw new IllegalArgumentException("统计日期范围无效");
            }
        }
    }

    public Map<String, Object> read(Query query) {
        var buckets = new LinkedHashMap<LocalDate, Map<String, Object>>();
        for (LocalDate day = query.start(); !day.isAfter(query.end()); day = day.plusDays(1)) {
            var row = emptyMetrics();
            row.put("date", day.toString());
            buckets.put(day, row);
        }
        var result = emptyMetrics();
        db.query("""
                select metric, cast(recorded_at as date) as metric_date, count(*) as total from (
                """ + METRIC_ROWS + """
                ) metric_rows where recorded_at >= ? and recorded_at < ?
                group by metric, cast(recorded_at as date)
                """, (RowCallbackHandler) row -> {
            String metric = row.getString("metric");
            var bucket = buckets.get(row.getObject("metric_date", LocalDate.class));
            long total = row.getLong("total");
            bucket.put(metric, total);
            result.put(metric, ((Number) result.get(metric)).longValue() + total);
        }, query.users(), query.companies(), query.jobs(), query.jobs(),
                query.start().atStartOfDay(), query.end().plusDays(1).atStartOfDay());
        if (query.allTime()) {
            db.query("select metric, count(*) as total from (" + METRIC_ROWS + ") metric_rows group by metric",
                    (RowCallbackHandler) row -> result.put(row.getString("metric"), row.getLong("total")),
                    query.users(), query.companies(), query.jobs(), query.jobs());
        }
        buckets.values().forEach(row -> row.put("count", row.get("applications")));
        result.put("trend", new ArrayList<>(buckets.values()));
        return result;
    }

    public Map<String, Object> recruiter(long companyId, LocalDate day) {
        if (companyId <= 0 || day.equals(LocalDate.MAX)) {
            throw new IllegalArgumentException("企业或统计日期无效");
        }
        var start = day.atStartOfDay();
        var end = day.plusDays(1).atStartOfDay();
        return db.queryForObject("""
                select
                    (select count(*) from jobs where company_id=? and status='OPEN') as open_jobs,
                    (select count(*) from applications a join jobs j on j.id=a.job_id
                        where j.company_id=? and a.applied_at >= ? and a.applied_at < ?) as new_applications,
                    (select count(*) from applications a join jobs j on j.id=a.job_id
                        where j.company_id=? and a.status='SUBMITTED') as pending_applications,
                    (select count(*) from interviews i join applications a on a.id=i.application_id
                        join jobs j on j.id=a.job_id where j.company_id=? and i.status='SCHEDULED'
                        and i.starts_at >= ? and i.starts_at < ?) as today_interviews
                """, (row, rowNum) -> Map.of(
                    "openJobs", row.getLong("open_jobs"),
                    "newApplications", row.getLong("new_applications"),
                    "pendingApplications", row.getLong("pending_applications"),
                    "todayInterviews", row.getLong("today_interviews")),
                companyId, companyId, start, end, companyId, companyId, start, end);
    }

    private static Map<String, Object> emptyMetrics() {
        var values = new LinkedHashMap<String, Object>();
        METRICS.forEach(metric -> values.put(metric, 0L));
        return values;
    }
}
