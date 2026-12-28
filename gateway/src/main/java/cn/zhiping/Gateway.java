package cn.zhiping;

import java.util.UUID;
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

    @Bean
    GlobalFilter requestGuard() {
        var running = new AtomicInteger();
        return (exchange, chain) -> {
            var request = exchange.getRequest();
            var trace = UUID.randomUUID().toString();
            exchange.getResponse().getHeaders().set("X-Request-Id", trace);
            var guarded = request.mutate().headers(headers -> headers.set("X-Request-Id", trace)).build();
            if (!request.getPath().value().startsWith("/api/ai/")) {
                return chain.filter(exchange.mutate().request(guarded).build());
            }
            if (running.incrementAndGet() > 4) {
                running.decrementAndGet();
                return rejectBusy(exchange);
            }
            return Mono.defer(() -> chain.filter(exchange.mutate().request(guarded).build()))
                    .doFinally(signal -> running.decrementAndGet());
        };
    }

    private Mono<Void> rejectBusy(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().set("Retry-After", "3");
        return exchange.getResponse().setComplete();
    }
}
