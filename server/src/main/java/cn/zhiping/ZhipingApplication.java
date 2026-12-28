package cn.zhiping;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.session.web.http.DefaultCookieSerializer;

@SpringBootApplication
public class ZhipingApplication {
    public static void main(String[] args) {
        SpringApplication.run(ZhipingApplication.class, args);
    }

    @Bean
    BCryptPasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @ConditionalOnProperty(name = "zhiping.access", havingValue = "https")
    DefaultCookieSerializer controlledCookie() {
        var cookie = new DefaultCookieSerializer();
        cookie.setCookieName("__Host-ZHIPING_SESSION");
        cookie.setCookiePath("/");
        cookie.setUseSecureCookie(true);
        cookie.setUseHttpOnlyCookie(true);
        cookie.setSameSite("Strict");
        return cookie;
    }

    @Bean
    FilterRegistrationBean<Filter> apiCachePolicy(ApplicationAvailability availability) {
        // Workspace, recruiting and AI responses can all contain private resume information.
        Filter filter = (request, response, chain) -> {
            ((HttpServletResponse) response).setHeader("Cache-Control", "no-store");
            if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) {
                ((HttpServletResponse) response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            chain.doFilter(request, response);
        };
        var registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/*");
        return registration;
    }
}
