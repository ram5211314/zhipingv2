package cn.zhiping;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class ServiceDiscovery {
    enum Service {
        FAIRS("zhiping-fairs", "fairs-rpc", 8099),
        APPLICATIONS("zhiping-applications", "applications-rpc", 8098),
        RESUMES("zhiping-resumes", "resumes-rpc", 8097),
        JOBS("zhiping-jobs", "jobs-rpc", 8096),
        USERS("zhiping-users", "users-rpc", 8094),
        COMPANIES("zhiping-companies", "companies-rpc", 8095),
        NOTIFICATIONS("zhiping-notifications", "notice-rpc", 8093),
        ANALYTICS("zhiping-analytics", "analytics-rpc", 8092);

        final String name;
        final String alias;
        final int port;

        Service(String name, String alias, int port) {
            this.name = name;
            this.alias = alias;
            this.port = port;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ServiceDiscovery.class);
    private static final String PATH = "/nacos/v3/client/ns/instance/list?serviceName={service}&healthyOnly=true";
    private record Endpoint(String url, Instant expires) {}
    private final ConcurrentHashMap<Service, Endpoint> endpoints = new ConcurrentHashMap<>();
    private final RestClient registry;

    ServiceDiscovery(@Value("${zhiping.nacos.url:}") String url) {
        if (url.isBlank()) {
            registry = null;
            return;
        }
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(650))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(1200));
        registry = HttpTrace.client("nacos").requestFactory(factory).baseUrl(url).build();
    }

    boolean enabled() {
        return registry != null;
    }

    String current(Service service) {
        var cached = endpoints.get(service);
        return cached != null && cached.expires().isAfter(Instant.now()) ? cached.url() : null;
    }

    void invalidate(Service service, String failedUrl) {
        endpoints.computeIfPresent(service, (key, cached) -> cached.url().equals(failedUrl) ? null : cached);
    }

    @Scheduled(fixedDelay = 3000)
    void discover() {
        if (enabled()) for (var service : Service.values()) refresh(service);
    }

    private void refresh(Service service) {
        try {
            var response = registry.get().uri(PATH, service.name).retrieve().body(JsonNode.class);
            if (response == null || response.path("code").asInt(-1) != 0 || !response.path("data").isArray()) {
                throw new IllegalStateException("Unexpected registry response");
            }
            for (var instance : response.path("data")) {
                if (!instance.path("healthy").asBoolean() || !instance.path("enabled").asBoolean()
                        || instance.path("port").asInt() != service.port) continue;
                String ip = instance.path("ip").asText();
                // Verify the network alias before sending each service its own private credential.
                if (Arrays.stream(InetAddress.getAllByName(service.alias))
                        .noneMatch(address -> address.getHostAddress().equals(ip))) continue;
                if (current(service) == null) log.info("Discovered {} through Nacos", service.name);
                endpoints.put(service, new Endpoint("http://" + ip + ":" + service.port, Instant.now().plusSeconds(10)));
                return;
            }
            endpoints.remove(service);
        } catch (Exception unavailable) {
            if (current(service) == null && endpoints.remove(service) != null) {
                log.warn("Discovery expired for {}, using the database", service.name);
            }
        }
    }
}
