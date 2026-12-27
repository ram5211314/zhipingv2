package cn.zhiping;

import cn.zhiping.jobs.core.JobQuery;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class JobSearch {
    private static final Logger LOG = LoggerFactory.getLogger(JobSearch.class);
    private final JobCatalog catalog;
    private final JobSearchIndex index;

    JobSearch(JobCatalog catalog, JobSearchIndex index) {
        this.catalog = catalog;
        this.index = index;
    }

    Result search(String query, JobQuery filters) {
        var groups = JobSearchTerms.groups(query);
        List<Long> ids = null;
        if (index.enabled()) {
            try {
                ids = index.find(groups);
            } catch (RuntimeException e) {
                LOG.debug("Job search is using the database because Elasticsearch is unavailable: {}", e.getClass().getSimpleName());
            }
        }
        var selected = catalog.query(filters.withIds(ids));
        var items = selected.items().stream().map(row -> new Match(row, JobSearchTerms.score(row, groups)))
                .filter(match -> match.score() >= 0)
                .sorted(Comparator.comparingInt(Match::score).reversed()
                        .thenComparingLong(match -> ((Number) match.job().get("id")).longValue()))
                .map(Match::job).toList();
        return new Result(items, ids == null ? "database" : "elasticsearch", selected.source());
    }

    record Result(List<Map<String, Object>> items, String source, @JsonIgnore String catalogSource) {}

    private record Match(Map<String, Object> job, int score) {}
}
