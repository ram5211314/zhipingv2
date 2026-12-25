package cn.zhiping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class JobSearch {
    private static final Logger LOG = LoggerFactory.getLogger(JobSearch.class);
    private static final int SQL_BATCH_SIZE = 200;
    private static final String FILTERED_JOBS = RecruitmentApi.JOBS + " where " + RecruitmentApi.PUBLIC_JOB + """
              and (? = '' or j.city = ?)
              and (? = '' or j.experience = ?)
              and (? = '' or j.education = ?)
              and (? = '' or j.district = ?)
              and (? = '' or j.category = ?)
              and (? = '' or j.channel = ?)
              and (? = 0 or j.company_id = ?)
            """;

    private final ApiSupport store;
    private final JobSearchIndex index;

    JobSearch(ApiSupport store, JobSearchIndex index) {
        this.store = store;
        this.index = index;
    }

    Result search(String query, Filters filters) {
        var groups = JobSearchTerms.groups(query);
        List<Long> ids = null;
        if (index.enabled()) {
            try {
                ids = index.find(groups);
            } catch (RuntimeException e) {
                LOG.debug("Job search is using the database because Elasticsearch is unavailable: {}", e.getClass().getSimpleName());
            }
        }
        var args = filters.parameters();
        if (ids == null) {
            return result(store.rows(FILTERED_JOBS, args.toArray()), groups, "database");
        }

        var rows = new ArrayList<Map<String, Object>>();
        for (int start = 0; start < ids.size(); start += SQL_BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + SQL_BATCH_SIZE, ids.size()));
            var params = new ArrayList<Object>(args);
            params.addAll(batch);
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            rows.addAll(store.rows(FILTERED_JOBS + " and j.id in (" + placeholders + ")", params.toArray()));
        }
        return result(rows, groups, "elasticsearch");
    }

    private Result result(List<Map<String, Object>> rows, List<List<String>> groups, String source) {
        var items = rows.stream().map(row -> new Match(row, JobSearchTerms.score(row, groups)))
                .filter(match -> match.score() >= 0)
                .sorted(Comparator.comparingInt(Match::score).reversed()
                        .thenComparingLong(match -> ((Number) match.job().get("id")).longValue()))
                .map(Match::job).toList();
        return new Result(items, source);
    }

    record Filters(String city, String experience, String education, String district, String category,
                   String channel, Long companyId) {
        List<Object> parameters() {
            long company = companyId == null ? 0 : companyId;
            return List.of(city, city, experience, experience, education, education, district, district,
                    category, category, channel, channel, company, company);
        }
    }

    record Result(List<Map<String, Object>> items, String source) {}

    private record Match(Map<String, Object> job, int score) {}
}
