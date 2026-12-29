package cn.zhiping;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class NotificationClient {
    private static final Logger log = LoggerFactory.getLogger(NotificationClient.class);
    private static final ServiceDiscovery.Service TARGET = ServiceDiscovery.Service.NOTIFICATIONS;
    private static final ParameterizedTypeReference<List<Map<String, Object>>> NOTICES =
            new ParameterizedTypeReference<>() {};
    private final ServiceDiscovery discovery;
    private final RestClient service;

    NotificationClient(ServiceDiscovery discovery, @Value("${zhiping.notification.token:}") String token) {
        this.discovery = discovery;
        if (!enabled()) {
            service = null;
            return;
        }
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请设置内部通知服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(650))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(1200));
        service = HttpTrace.client("notifications").requestFactory(factory).defaultHeader("X-Notification-Token", token).build();
    }

    boolean enabled() {
        return discovery.enabled();
    }

    List<Map<String, Object>> history(long owner) {
        String url = discovery.current(TARGET);
        if (url == null) return null;
        try {
            return service.get().uri(url + "/internal/notices/" + owner).retrieve().body(NOTICES);
        } catch (RuntimeException unavailable) {
            discovery.invalidate(TARGET, url);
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
        String url = discovery.current(TARGET);
        if (url == null) return false;
        try {
            return service.post().uri(url + "/internal/notices" + path).retrieve().toBodilessEntity().getStatusCode().is2xxSuccessful();
        } catch (RuntimeException unavailable) {
            discovery.invalidate(TARGET, url);
            log.warn("Notification service unavailable, pending deliveries remain queued");
            return false;
        }
    }
}
