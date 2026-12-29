package cn.zhiping;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/** Request scope is restored even on exceptions and pooled Kafka/servlet threads. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
class HttpTrace extends OncePerRequestFilter {
    private static final String HEADER = "X-Request-Id";
    private static final String KEY = "zpRequestId";
    private static final Logger LOG = LoggerFactory.getLogger(HttpTrace.class);
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Set<String> METHODS = Set.of("GET","POST","PATCH","PUT","DELETE","OPTIONS","HEAD");
    private static final Set<String> AI = Set.of("/analyze", "/chat/plan", "/chat/compose",
            "/interview/step", "/recommend/review", "/embeddings");
    private static final Pattern ROUTE = Pattern.compile("/api/[a-z0-9_/{\\}-]{1,114}");

    static String current() {
        String id = MDC.get(KEY);
        return id == null ? UUID.randomUUID().toString() : id;
    }

    static class Scope implements AutoCloseable {
        private final String previous = MDC.get(KEY);
        Scope(String id) {
            MDC.put(KEY, id != null && ID.matcher(id).matches() ? id : UUID.randomUUID().toString());
        }
        public void close() {
            if (previous == null) MDC.remove(KEY);
            else MDC.put(KEY, previous);
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        try (var scope = new Scope(request.getHeader(HEADER))) {
            var span = new Span(current(), request.getMethod(), "-");
            response.setHeader(HEADER, span.id);
            boolean completed = false;
            try {
                chain.doFilter(request, response);
                completed = true;
            } finally {
                // Only the framework's static route template, never URI variables or a query string.
                String pattern = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
                        .toLowerCase(Locale.ROOT);
                String route = ROUTE.matcher(pattern).matches() ? pattern : "/other";
                span.finish(route, completed ? response.getStatus() : 500, completed ? null : "exception");
            }
        }
    }

    static RestClient.Builder client(String peer) {
        return RestClient.builder().requestInterceptor((request, body, next) -> {
            var span = new Span(current(), request.getMethod().name(), peer);
            request.getHeaders().set(HEADER, span.id);
            String route = outboundRoute(peer, request.getURI().getPath());
            try {
                var response = next.execute(request, body);
                if (!"nacos".equals(peer) || response.getStatusCode().isError()) {
                    span.finish(route, response.getStatusCode().value(), null);
                }
                return response;
            } catch (IOException | RuntimeException error) {
                span.failed(route, error);
                throw error;
            }
        });
    }

    private static String outboundRoute(String peer, String path) {
        if ("ai".equals(peer)) {
            if (AI.contains(path)) return path;
            if (path.startsWith("/drafts/")) return "/drafts/{owner}";
            return "/other";
        }
        if ("nacos".equals(peer)) return "/nacos/instances";
        // Client paths can contain account IDs and one-use tokens. Log fixed operation names only.
        return switch (peer) {
            case "applications" -> path.endsWith("/submit") ? "/internal/applications/submit"
                    : path.endsWith("/advance") ? "/internal/applications/advance" : "/internal/applications";
            case "notifications" -> "/internal/notices";
            case "users", "companies", "resumes", "fairs", "jobs", "analytics" -> "/internal/" + peer;
            default -> "/other";
        };
    }

    static final class Span {
        private final long ts = System.currentTimeMillis();
        private final long started = System.nanoTime();
        final String id;
        private final String method;
        private final String peer;
        Span(String id, String method, String peer) {
            this.id = id;
            this.method = METHODS.contains(method) ? method : "OTHER";
            this.peer = peer;
        }

        void failed(String route, Throwable error) {
            boolean timeout = error instanceof HttpTimeoutException || error instanceof java.net.SocketTimeoutException;
            finish(route, timeout ? 504 : 502, timeout ? "timeout" : "unavailable");
        }

        void finish(String route, int status, String failure) {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            String reason = failure != null ? failure : switch (status) {
                case 429 -> "limited";
                case 503 -> "unavailable";
                case 504 -> "timeout";
                default -> status >= 500 ? "server" : status >= 400 ? "client" : "ok";
            };
            LOG.info("ZP_HTTP {\"ts\":{},\"id\":\"{}\",\"service\":\"server\",\"kind\":\"{}\","
                    + "\"method\":\"{}\",\"route\":\"{}\",\"status\":{},\"ms\":{},\"peer\":\"{}\",\"reason\":\"{}\"}",
                    ts, id, peer.equals("-") ? "in" : "out", method, route, status, elapsed, peer, reason);
        }
    }
}
