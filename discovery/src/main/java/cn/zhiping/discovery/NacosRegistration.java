package cn.zhiping.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
@ConditionalOnProperty(name = "zhiping.nacos.url")
public class NacosRegistration {
    private static final Logger log = LoggerFactory.getLogger(NacosRegistration.class);
    private static final String PATH = "/nacos/v3/client/ns/instance";
    private final RestClient nacos;
    private final java.net.URI registry;
    private final String serviceName;
    private final int port;
    private volatile boolean ready;
    private String registration;
    private boolean registered;

    NacosRegistration(@Value("${zhiping.nacos.url}") String url, @Value("${server.port}") int port,
                      @Value("${spring.application.name}") String serviceName) {
        registry = java.net.URI.create(url);
        if (!serviceName.matches("[a-z0-9-]+")) throw new IllegalArgumentException("Invalid service name");
        this.serviceName = serviceName;
        this.port = port;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(1));
        factory.setReadTimeout(Duration.ofSeconds(2));
        nacos = RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        ready = true;
        renew();
    }

    @Scheduled(fixedDelay = 4000, initialDelay = 4000)
    synchronized void renew() {
        if (!ready) return;
        try {
            if (!registered) {
                // Select the registry-facing interface on a multi-network container.
                try (var socket = new DatagramSocket()) {
                    socket.connect(new InetSocketAddress(registry.getHost(), registry.getPort() > 0 ? registry.getPort() : 8848));
                    registration = "serviceName=" + serviceName + "&ephemeral=true&ip="
                            + socket.getLocalAddress().getHostAddress() + "&port=" + port;
                }
            }
            var reply = nacos.post().uri(PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(registration + "&heartBeat=" + registered).retrieve().body(JsonNode.class);
            boolean ok = reply != null && reply.path("code").asInt(-1) == 0 && "ok".equals(reply.path("data").asText());
            if (ok && !registered) log.info("{} registered with Nacos", serviceName);
            if (!ok && registered) log.warn("Nacos lease lost, registering again");
            registered = ok;
        } catch (Exception unavailable) {
            if (registered) log.warn("Nacos unavailable, registration will retry");
            registered = false;
        }
    }

    @PreDestroy
    synchronized void stop() {
        ready = false;
        if (!registered) return;
        try {
            nacos.delete().uri(PATH + "?" + registration).retrieve().toBodilessEntity();
        } catch (RuntimeException ignored) {
            log.warn("Nacos deregistration failed, ephemeral lease will expire");
        }
    }
}
