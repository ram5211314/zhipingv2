package cn.zhiping.notifications;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration(proxyBeanMethods = false)
class NotificationAuthorization {
    @Bean
    FilterRegistrationBean<Filter> notificationTokenFilter(@Value("${ZHIPING_NOTIFICATION_TOKEN:}") String token) {
        if (token.isBlank() || token.codePointCount(0, token.length()) < 32) {
            throw new IllegalStateException("ZHIPING_NOTIFICATION_TOKEN must contain at least 32 characters");
        }

        byte[] expected = digest(token);
        Filter filter = (request, response, chain) -> {
            String supplied = ((HttpServletRequest) request).getHeader("X-Notification-Token");
            // Both digests have the same length, regardless of the header and secret lengths.
            if (!MessageDigest.isEqual(expected, digest(Objects.toString(supplied, "")))) {
                ((HttpServletResponse) response).setStatus(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            chain.doFilter(request, response);
        };

        var registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/internal/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
