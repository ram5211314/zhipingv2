package cn.zhiping;

import cn.zhiping.analytics.core.AnalyticsStatistics;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import static cn.zhiping.ApiSupport.*;

@Component
class AdminAnalytics {
    private static final Logger LOG = LoggerFactory.getLogger(AdminAnalytics.class);
    private static final ParameterizedTypeReference<Map<String, Object>> RESPONSE_TYPE = new ParameterizedTypeReference<>() {};
    private final AnalyticsStatistics local;
    private static final ServiceDiscovery.Service TARGET = ServiceDiscovery.Service.ANALYTICS;
    private static final Set<String> COMPANY_FIELDS = Set.of("openJobs", "newApplications", "pendingApplications", "todayInterviews");
    private static final Set<String> TOTALS = Set.of("users", "companies", "jobs", "applications");
    private final RestClient remote;
    private final String staticUrl;
    private final ServiceDiscovery discovery;

    AdminAnalytics(ApiSupport store, ServiceDiscovery discovery, @Value("${ZHIPING_ANALYTICS_URL:}") String url,
                   @Value("${ZHIPING_ANALYTICS_TOKEN:}") String token) {
        local = new AnalyticsStatistics(store.db);
        this.discovery = discovery;
        staticUrl = url;
        remote = token.isBlank() ? null : createClient(token);
    }

    Map<String, Object> read(List<String> permissions, String from, String to) {
        LocalDate end = to.isBlank() ? LocalDate.now() : date(to);
        LocalDate start = from.isBlank() ? end.minusDays(29) : date(from);
        AnalyticsStatistics.Query query;
        try {
            query = new AnalyticsStatistics.Query(start, end, from.isBlank() && to.isBlank(),
                    permissions.contains("users"), permissions.contains("companies"), permissions.contains("jobs"));
        } catch (IllegalArgumentException e) {
            throw fail(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        var request = UriComponentsBuilder.fromPath("/internal/analytics/stats")
                .queryParam("start", start).queryParam("end", end).queryParam("allTime", query.allTime())
                .queryParam("users", query.users()).queryParam("companies", query.companies()).queryParam("jobs", query.jobs());
        return fetch(request, result -> validOverview(result, query), () -> local.read(query));
    }

    Map<String, Object> recruiter(long companyId) {
        LocalDate day = LocalDate.now();
        var request = UriComponentsBuilder.fromPath("/internal/analytics/recruiter")
                .queryParam("companyId", companyId).queryParam("day", day);
        var result = fetch(request, row -> row.keySet().equals(COMPANY_FIELDS)
                && COMPANY_FIELDS.stream().allMatch(field -> count(row.get(field))),
                () -> local.recruiter(companyId, day));
        result.put("day", day.toString());
        return result;
    }

    private static boolean count(Object value) {
        return (value instanceof Integer || value instanceof Long) && ((Number) value).longValue() >= 0;
    }

    private static boolean validOverview(Map<String, Object> result, AnalyticsStatistics.Query query) {
        if (result.size() != 5 || !(result.get("trend") instanceof List<?> trend)
                || trend.size() != ChronoUnit.DAYS.between(query.start(), query.end()) + 1
                || !validTotals(result, query)) return false;
        for (int i = 0; i < trend.size(); i++) {
            if (!(trend.get(i) instanceof Map<?, ?> row) || row.size() != 6 || !validTotals(row, query)
                    || !query.start().plusDays(i).toString().equals(row.get("date"))
                    || !row.get("applications").equals(row.get("count"))) return false;
        }
        return true;
    }

    private static boolean validTotals(Map<?, ?> row, AnalyticsStatistics.Query query) {
        if (!TOTALS.stream().allMatch(field -> count(row.get(field)))) return false;
        return (query.users() || ((Number) row.get("users")).longValue() == 0)
                && (query.companies() || ((Number) row.get("companies")).longValue() == 0)
                && (query.jobs() || (((Number) row.get("jobs")).longValue() == 0
                    && ((Number) row.get("applications")).longValue() == 0));
    }

    private Map<String, Object> fetch(UriComponentsBuilder request, Predicate<Map<String, Object>> valid,
                                      Supplier<Map<String, Object>> fallback) {
        String url = discovery.enabled() ? discovery.current(TARGET) : staticUrl;
        if (remote != null && url != null && !url.isBlank()) {
            try {
                var result = remote.get().uri(java.net.URI.create(url + request.toUriString()))
                        .retrieve().body(RESPONSE_TYPE);
                if (result != null && valid.test(result)) {
                    var stats = new LinkedHashMap<>(result);
                    stats.put("source", "analytics-service");
                    return stats;
                }
                LOG.warn("Analytics service returned an incomplete response. Using local statistics.");
            } catch (RestClientException | IllegalArgumentException e) {
                LOG.warn("Analytics service request failed ({}). Using local statistics.", e.getClass().getSimpleName());
            }
            if (discovery.enabled()) discovery.invalidate(TARGET, url);
        }
        var stats = new LinkedHashMap<>(fallback.get());
        stats.put("source", "database");
        return stats;
    }

    private static RestClient createClient(String token) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        var requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(2));
        return HttpTrace.client("analytics").requestFactory(requests)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }
}
