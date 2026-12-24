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
import static cn.zhiping.ApiSupport.*;

@Component
class AdminAnalytics {
    private static final Logger LOG = LoggerFactory.getLogger(AdminAnalytics.class);
    private static final ParameterizedTypeReference<Map<String, Object>> RESPONSE_TYPE = new ParameterizedTypeReference<>() {};
    private final AnalyticsStatistics local;
    private final RestClient remote;

    AdminAnalytics(ApiSupport store, @Value("${ZHIPING_ANALYTICS_URL:}") String url,
                   @Value("${ZHIPING_ANALYTICS_TOKEN:}") String token) {
        local = new AnalyticsStatistics(store.db);
        remote = url.isBlank() || token.isBlank() ? null : createClient(url, token);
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
        if (remote != null) {
            try {
                var result = remote.get().uri(uri -> uri.path("/internal/analytics/stats")
                                .queryParam("start", query.start()).queryParam("end", query.end())
                                .queryParam("allTime", query.allTime()).queryParam("users", query.users())
                                .queryParam("companies", query.companies()).queryParam("jobs", query.jobs()).build())
                        .retrieve().body(RESPONSE_TYPE);
                if (result != null && result.get("trend") instanceof List<?> trend
                        && trend.size() == ChronoUnit.DAYS.between(start, end) + 1) {
                    var stats = new LinkedHashMap<>(result);
                    stats.put("source", "analytics-service");
                    return stats;
                }
                LOG.warn("Analytics service returned an incomplete response. Using local statistics.");
            } catch (RestClientException | IllegalArgumentException e) {
                LOG.warn("Analytics service request failed ({}). Using local statistics.", e.getClass().getSimpleName());
            }
        }
        return local.read(query);
    }

    private static RestClient createClient(String url, String token) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        var requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(2));
        return RestClient.builder().baseUrl(url).requestFactory(requests)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }
}
