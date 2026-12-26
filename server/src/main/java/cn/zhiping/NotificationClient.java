package cn.zhiping;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class NotificationClient {
    private static final Logger log = LoggerFactory.getLogger(NotificationClient.class);
    private static final String PATH = "/nacos/v3/client/ns/instance/list?serviceName=zhiping-notifications&healthyOnly=true";
    private static final ParameterizedTypeReference<List<Map<String, Object>>> NOTICES =
            new ParameterizedTypeReference<>() {};
    private final RestClient registry;
    private final RestClient service;
    private volatile Endpoint endpoint;
    private record Endpoint(String url, Instant expires) {}

    NotificationClient(@Value("${zhiping.nacos.url:}") String url,
                       @Value("${zhiping.notification.token:}") String token) {
        if (url.isBlank()) {
            registry = service = null;
            return;
        }
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请设置内部通知服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(650))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(1200));
        registry = RestClient.builder().requestFactory(factory).baseUrl(url).build();
        service = RestClient.builder().requestFactory(factory).defaultHeader("X-Notification-Token", token).build();
    }

    boolean enabled() {
        return registry != null;
    }

    @Scheduled(fixedDelay = 3000)
    void discover() {
        if (!enabled()) return;
        try {
            var response = registry.get().uri(PATH).retrieve().body(JsonNode.class);
            if (response == null || response.path("code").asInt(-1) != 0 || !response.path("data").isArray()) {
                throw new IllegalStateException("Unexpected registry response");
            }
            for (var instance : response.path("data")) {
                if (!instance.path("healthy").asBoolean() || !instance.path("enabled").asBoolean()
                        || instance.path("port").asInt() != 8093) continue;
                String ip = instance.path("ip").asText();
                // Do not forward a service credential to an arbitrary registry entry.
                if (Arrays.stream(InetAddress.getAllByName("notice-rpc"))
                        .noneMatch(address -> address.getHostAddress().equals(ip))) continue;
                if (endpoint == null) log.info("Discovered notification service through Nacos");
                endpoint = new Endpoint("http://" + ip + ":8093/internal/notices", Instant.now().plusSeconds(10));
                return;
            }
            endpoint = null;
        } catch (Exception unavailable) {
            if (endpoint != null && current() == null) {
                endpoint = null;
                log.warn("Notification discovery expired, history will use the database");
            }
        }
    }

    private String current() {
        var cached = endpoint;
        return cached != null && cached.expires().isAfter(Instant.now()) ? cached.url() : null;
    }

    List<Map<String, Object>> history(long owner) {
        String url = current();
        if (url == null) return null;
        try {
            return service.get().uri(url + "/" + owner).retrieve().body(NOTICES);
        } catch (RuntimeException unavailable) {
            endpoint = null;
            return null;
        }
    }

    boolean markRead(long owner, long noticeId) {
        return post("/" + owner + "/read/" + noticeId);
    }

    boolean deliver(long taskId) {
        return post("/deliver/" + taskId);
    }

    private boolean post(String path) {
        String url = current();
        if (url == null) return false;
        try {
            return service.post().uri(url + path).retrieve().toBodilessEntity().getStatusCode().is2xxSuccessful();
        } catch (RuntimeException unavailable) {
            endpoint = null;
            log.warn("Notification service unavailable, pending deliveries remain queued");
            return false;
        }
    }
}
