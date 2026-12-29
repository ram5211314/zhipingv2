package cn.zhiping;

import cn.zhiping.jobs.core.JobQuery;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import static cn.zhiping.ServiceDiscovery.Service.JOBS;

@Component
class JobCatalog {
    record Result(List<Map<String, Object>> items, String source) {}

    private static final Logger LOG = LoggerFactory.getLogger(JobCatalog.class);
    private static final ParameterizedTypeReference<List<Map<String, Object>>> ROWS =
            new ParameterizedTypeReference<>() {};
    private static final Set<String> FIELDS = Set.of("id", "title", "salary", "city", "experience", "education",
            "skills", "description", "requirements", "status", "updated_at", "created_at", "company_id",
            "district", "address", "category", "channel", "company", "industry", "mark");
    private final JdbcTemplate db;
    private final ServiceDiscovery discovery;
    private final RestClient client;

    JobCatalog(JdbcTemplate db, ServiceDiscovery discovery, @Value("${zhiping.jobs.token:}") String token) {
        this.db = db;
        this.discovery = discovery;
        if (!discovery.enabled()) {
            client = null;
            return;
        }
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请配置职位服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(1));
        client = HttpTrace.client("jobs").requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    Result query(JobQuery query) {
        String url = discovery.current(JOBS);
        if (client != null && url != null) {
            try {
                return new Result(read(query, url), "jobs-service");
            } catch (RestClientException | IllegalArgumentException e) {
                LOG.warn("Job lookup failed ({}), querying locally", e.getClass().getSimpleName());
                discovery.invalidate(JOBS, url);
            }
        }
        // If any batch failed, discard all remote results. Never return partial search results.
        return new Result(read(query, null), "database");
    }

    private List<Map<String, Object>> read(JobQuery query, String url) {
        List<Long> ids = query.ids();
        if (ids == null || ids.size() <= JobQuery.BATCH_SIZE) return batch(query, url);
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < ids.size(); i += JobQuery.BATCH_SIZE) {
            rows.addAll(batch(query.withIds(ids.subList(i, Math.min(i + JobQuery.BATCH_SIZE, ids.size()))), url));
        }
        return rows;
    }

    private List<Map<String, Object>> batch(JobQuery query, String url) {
        if (url == null) return query.read(db);
        var rows = client.post().uri(url + "/internal/jobs/query").body(query).retrieve().body(ROWS);
        if (!valid(rows, query)) throw new IllegalArgumentException("Invalid job results");
        return rows;
    }

    private boolean valid(List<Map<String, Object>> rows, JobQuery query) {
        if (rows == null) return false;
        var seen = new HashSet<Long>();
        for (var row : rows) {
            if (row == null || !row.keySet().equals(FIELDS) || !"OPEN".equals(row.get("status"))
                    || !positiveId(row.get("id")) || !positiveId(row.get("company_id"))) return false;
            long id = ((Number) row.get("id")).longValue();
            long company = ((Number) row.get("company_id")).longValue();
            if (!seen.add(id) || (query.ids() != null && !query.ids().contains(id))) return false;
            if (query.companyId() != null && query.companyId() != 0 && query.companyId() != company) return false;
            for (String field : FIELDS) {
                if (!field.equals("id") && !field.equals("company_id") && !(row.get(field) instanceof String)) return false;
            }
        }
        return true;
    }

    private static boolean positiveId(Object value) {
        return (value instanceof Integer || value instanceof Long) && ((Number) value).longValue() > 0;
    }
}
