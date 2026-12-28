package cn.zhiping;

import cn.zhiping.jobs.core.JobQuery;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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
    private final JobVectors vectors;

    JobSearch(JobCatalog catalog, JobSearchIndex index, JobVectors vectors) {
        this.catalog = catalog;
        this.index = index;
        this.vectors = vectors;
    }

    Result search(String query, String mode, JobQuery filters) {
        var groups = JobSearchTerms.groups(query);
        boolean semantic = mode.equals("hybrid") && JobSearchTerms.tokens(query).stream().anyMatch(JobSearchTerms::han);
        List<Long> ids = null;
        if (index.enabled()) {
            try {
                ids = index.find(groups);
            } catch (RuntimeException e) {
                LOG.debug("Job search is using the database because Elasticsearch is unavailable: {}", e.getClass().getSimpleName());
            }
        }
        String semanticSource = semantic ? "unavailable" : "disabled";
        Map<Long, JobVectors.Hit> hits = Map.of();
        if (semantic && ids != null) {
            try {
                hits = index.semantic(vectors.query(query), filters);
                semanticSource = "elasticsearch";
            } catch (RuntimeException e) {
                LOG.debug("Semantic index unavailable ({})", e.getClass().getSimpleName());
            }
        }
        // Both retrieval paths pass through the same live visibility and structured filters.
        if (!hits.isEmpty()) {
            var combined = new HashSet<>(ids);
            combined.addAll(hits.keySet());
            ids = List.copyOf(combined);
        }
        var selected = catalog.query(filters.withIds(ids));
        if (semantic && !index.enabled()) {
            try {
                hits = vectors.local(query, selected.items());
                semanticSource = "local";
            } catch (RuntimeException e) {
                LOG.debug("Local semantic search unavailable ({})", e.getClass().getSimpleName());
            }
        }
        var exact = selected.items().stream().map(row -> new Match(row, JobSearchTerms.score(row, groups)))
                .filter(match -> match.score() >= 0)
                .sorted(Comparator.comparingInt(Match::score).reversed()
                        .thenComparingLong(match -> id(match.job())))
                .map(Match::job).toList();
        var items = new ArrayList<>(exact);
        var added = new ArrayList<Long>();
        if (!hits.isEmpty()) {
            var seen = new HashSet<>(exact.stream().map(JobSearch::id).toList());
            var required = groups.stream().filter(group -> group.stream().noneMatch(JobSearchTerms::han)).toList();
            var candidates = new ArrayList<Related>();
            double best = 0;
            for (var row : selected.items()) {
                var hit = hits.get(id(row));
                if (hit != null && hit.similarity() >= .34
                        && hit.key().equals(JobVectors.key(JobVectors.text(row)))
                        && JobSearchTerms.score(row, required) >= 0) {
                    best = Math.max(best, hit.similarity());
                    if (!seen.contains(id(row))) candidates.add(new Related(row, hit.similarity()));
                }
            }
            candidates.sort(Comparator.comparingDouble(Related::similarity).reversed()
                    .thenComparingLong(hit -> id(hit.job())));
            // Avoid filling a filtered list with weak matches just because its best score is low.
            int limit = best < .40 ? 2 : 5;
            for (var hit : candidates) {
                if (added.size() == limit || hit.similarity() < best - .025) break;
                items.add(hit.job());
                added.add(id(hit.job()));
            }
        }
        return new Result(items, ids == null ? "database" : "elasticsearch", selected.source(), mode, semanticSource, added);
    }

    private static long id(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    record Result(List<Map<String, Object>> items, String source, @JsonIgnore String catalogSource,
                  String mode, String semanticSource, List<Long> semanticIds) {}

    private record Related(Map<String, Object> job, double similarity) {}
    private record Match(Map<String, Object> job, int score) {}
}
