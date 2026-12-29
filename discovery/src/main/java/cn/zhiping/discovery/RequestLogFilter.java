package cn.zhiping.discovery;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLogFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(RequestLogFilter.class);
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern ROUTE = Pattern.compile("/[a-z0-9/_{}-]{0,119}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD");
    private static final Set<String> SERVICES = Set.of("analytics", "notifications", "users", "companies",
            "jobs", "resumes", "applications", "fairs");
    private final String service;

    RequestLogFilter(@Value("${spring.application.name}") String applicationName) {
        service = applicationName.startsWith("zhiping-") ? applicationName.substring("zhiping-".length()) : "";
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !SERVICES.contains(service) || request.getRequestURI().equals(request.getContextPath() + "/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long ts = System.currentTimeMillis();
        long start = System.nanoTime();
        String supplied = request.getHeader("X-Request-Id");
        String id = supplied != null && REQUEST_ID.matcher(supplied).matches() ? supplied : UUID.randomUUID().toString();
        String method = METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER";

        Outcome outcome = null;
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error failure) {
            outcome = failureOutcome(failure);
            throw failure;
        } finally {
            String route = matchedRoute(request);
            if (!route.equals("/health")) {
                int status = response.getStatus();
                if (outcome == null) {
                    outcome = status >= 100 && status <= 599
                            ? new Outcome(status, reason(status)) : new Outcome(500, "exception");
                }
                LOG.info("ZP_HTTP {\"ts\":{},\"id\":\"{}\",\"service\":\"{}\",\"kind\":\"in\",\"method\":\"{}\","
                                + "\"route\":\"{}\",\"status\":{},\"ms\":{},\"peer\":\"-\",\"reason\":\"{}\"}",
                        ts, id, service, method, route, outcome.status(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), outcome.reason());
            }
        }
    }

    private static String matchedRoute(HttpServletRequest request) {
        // The resource handler's catch-all and unmapped requests have no controller template.
        if (request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod
                && request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern) {
            String route = pattern.toLowerCase(Locale.ROOT);
            if (ROUTE.matcher(route).matches()) return route;
        }
        return "/other";
    }

    private static String reason(int status) {
        return switch (status) {
            case 429 -> "limited";
            case 499 -> "cancelled";
            case 502, 503 -> "unavailable";
            case 504 -> "timeout";
            default -> status >= 500 ? "server" : status >= 400 ? "client" : "ok";
        };
    }

    private static Outcome failureOutcome(Throwable failure) {
        // Bound the cause traversal in case an application exception has a cyclic cause chain.
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof ClientAbortException || failure instanceof AsyncRequestNotUsableException
                    || failure instanceof CancellationException || failure instanceof InterruptedException) {
                return new Outcome(499, "cancelled");
            }
            if (failure instanceof SocketTimeoutException || failure instanceof HttpTimeoutException
                    || failure instanceof TimeoutException) {
                return new Outcome(504, "timeout");
            }
            if (failure instanceof InterruptedIOException) return new Outcome(499, "cancelled");
            if (failure instanceof SocketException || failure instanceof UnknownHostException
                    || failure instanceof SSLException) {
                return new Outcome(502, "unavailable");
            }
        }
        return new Outcome(500, "exception");
    }

    private record Outcome(int status, String reason) {}
}
