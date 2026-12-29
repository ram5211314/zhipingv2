package cn.zhiping.applications;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;

@Configuration(proxyBeanMethods = false)
class ApplicationsAuthorization {
    private static final String BEARER_PREFIX = "Bearer ";

    @Bean
    FilterRegistrationBean<Filter> applicationsTokenFilter(@Value("${ZHIPING_APPLICATIONS_TOKEN:}") String token) {
        if (token.isBlank() || token.codePointCount(0, token.length()) < 32) {
            throw new IllegalStateException("ZHIPING_APPLICATIONS_TOKEN must contain at least 32 characters");
        }

        byte[] expected = digest(token);
        Filter filter = (request, response, chain) -> {
            var httpRequest = (HttpServletRequest) request;
            var httpResponse = (HttpServletResponse) response;
            httpResponse.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());

            String header = httpRequest.getHeader(HttpHeaders.AUTHORIZATION);
            String supplied = header != null && header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
                    ? header.substring(BEARER_PREFIX.length())
                    : "";
            // Compare equal-length digests regardless of the supplied token length.
            if (!MessageDigest.isEqual(expected, digest(supplied))) {
                httpResponse.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                httpResponse.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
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
