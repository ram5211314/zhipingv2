package cn.zhiping;

import java.util.UUID;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.SignalType;
import org.springframework.web.server.ResponseStatusException;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;

@SpringBootApplication
public class Gateway {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(Gateway.class);
        app.setDefaultProperties(java.util.Map.of(
                "server.address", "127.0.0.1",
                "server.port", "8090",
                "spring.cloud.gateway.httpclient.connect-timeout", "2000",
                "spring.cloud.gateway.httpclient.response-timeout", "30s"));
        app.run(args);
    }

    @Bean
    WebFilter responseHeaders() {
        return (exchange, chain) -> {
            var headers = exchange.getResponse().getHeaders();
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "same-origin");
            headers.set("X-Frame-Options", "SAMEORIGIN");
            if (exchange.getRequest().getSslInfo() != null) {
                headers.set("Strict-Transport-Security", "max-age=86400");
            }
            return chain.filter(exchange);
        };
    }

    @Bean
    RouteLocator routes(RouteLocatorBuilder routes) {
        return routes.routes()
                .route("recruitment", route -> route.path("/api/**")
                        .filters(filters -> filters.removeRequestHeader("X-User-Id")
                                .removeRequestHeader("X-Company-Id").removeRequestHeader("X-Zhiping-Service")
                                .removeRequestHeader("X-Zhiping-Service-Token"))
                        .uri(System.getenv().getOrDefault("ZHIPING_SERVER_URL", "http://127.0.0.1:8080")))
                .build();
    }

    private static final Logger LOG = LoggerFactory.getLogger(Gateway.class);
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD");
    private static final Set<String> PATHS = Set.of("/api/jobs", "/api/jobs/search", "/api/workspace",
            "/api/resume", "/api/files", "/api/session", "/api/applications", "/api/admin/jobs",
            "/api/recruiter/jobs", "/api/recruiter/applications", "/api/ai/chat", "/api/ai/chat/verify",
            "/api/ai/interview", "/api/ai/recommendations", "/api/ai/recommendations/verify", "/api/ai/draft",
            "/api/ai/parse", "/api/ai/match", "/api/ai/parse/tasks", "/api/ai/parse/tasks/latest");

    private static String route(String path) {
        if (PATHS.contains(path)) return path;
        if (path.startsWith("/api/actions/")) return "/api/actions/{type}";
        if (path.startsWith("/api/jobs/")) return "/api/jobs/{id}";
        if (path.startsWith("/api/files/")) return "/api/files/{id}";
        if (path.startsWith("/api/applications/")) return "/api/applications/{id}";
        if (path.startsWith("/api/ai/parse/tasks/")) return "/api/ai/parse/tasks/{id}";
        if (path.startsWith("/api/ai/draft/")) return "/api/ai/draft/{id}";
        return "/other";
    }

    @Bean
    GlobalFilter requestGuard() {
        var running = new AtomicInteger();
        return (exchange, chain) -> Mono.defer(() -> {
            long ts = System.currentTimeMillis();
            long start = System.nanoTime();
            var request = exchange.getRequest();
            String path = request.getPath().value();
            String method = request.getMethod().name();
            String trace = UUID.randomUUID().toString();
            var response = exchange.getResponse();
            response.beforeCommit(() -> {
                response.getHeaders().set("X-Request-Id", trace);
                return Mono.empty();
            });
            var guarded = request.mutate().headers(h -> h.set("X-Request-Id", trace)).build();
            boolean ai = path.startsWith("/api/ai/");
            boolean limited = ai && running.incrementAndGet() > 4;
            Mono<Void> next = limited ? rejectBusy(exchange)
                    : Mono.defer(() -> chain.filter(exchange.mutate().request(guarded).build()));
            return next.onErrorResume(error -> {
                if (response.isCommitted()) return Mono.error(error);
                var code = error instanceof ResponseStatusException failure ? failure.getStatusCode()
                        : error instanceof java.util.concurrent.TimeoutException ? HttpStatus.GATEWAY_TIMEOUT
                        : HttpStatus.BAD_GATEWAY;
                response.setStatusCode(code);
                response.getHeaders().setCacheControl("no-store");
                return response.setComplete();
            }).doFinally(signal -> {
                if (ai) running.decrementAndGet();
                int status = signal == SignalType.CANCEL ? 499 : signal == SignalType.ON_ERROR ? 502
                        : response.getStatusCode() == null ? 200 : response.getStatusCode().value();
                String reason = switch (status) {
                    case 429 -> "limited";
                    case 499 -> "cancelled";
                    case 502, 503 -> "unavailable";
                    case 504 -> "timeout";
                    default -> status >= 500 ? "server" : status >= 400 ? "client" : "ok";
                };
                LOG.info("ZP_HTTP {\"ts\":{},\"id\":\"{}\",\"service\":\"gateway\",\"kind\":\"in\","
                        + "\"method\":\"{}\",\"route\":\"{}\",\"status\":{},\"ms\":{},\"peer\":\"-\",\"reason\":\"{}\"}",
                        ts, trace, METHODS.contains(method) ? method : "OTHER", route(path), status,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), reason);
            });
        });
    }

    private Mono<Void> rejectBusy(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().set("Retry-After", "3");
        return exchange.getResponse().setComplete();
    }
}
