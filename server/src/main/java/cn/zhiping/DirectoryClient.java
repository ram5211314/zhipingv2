package cn.zhiping;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import static cn.zhiping.ServiceDiscovery.Service.*;

@Component
class DirectoryClient {
    record Account(Long id, String name, String role, Long companyId, String status, Long version) {
        boolean validFor(long expectedId) {
            return id != null && id == expectedId && name != null && !name.isBlank()
                    && role != null && Set.of("ADMIN", "RECRUITER", "CANDIDATE").contains(role)
                    && (!role.equals("RECRUITER") || (companyId != null && companyId > 0))
                    && status != null && version != null && version > 0;
        }
    }
    record Company(Long id, String status) {}
    record Listing(Long id, String name, String industry, String mark, String intro, String address,
                   String size, String status, String reason) {
        boolean isPublic() {
            return id != null && id > 0 && name != null && industry != null && mark != null
                    && intro != null && address != null && size != null
                    && "ACTIVE".equals(status) && "".equals(reason);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DirectoryClient.class);
    private final ServiceDiscovery discovery;
    private final RestClient users;
    private final RestClient companies;

    DirectoryClient(ServiceDiscovery discovery, @Value("${zhiping.users.token:}") String userToken,
                    @Value("${zhiping.companies.token:}") String companyToken) {
        this.discovery = discovery;
        users = client("users", userToken);
        companies = client("companies", companyToken);
    }

    private RestClient client(String peer, String token) {
        if (!discovery.enabled()) return null;
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请配置用户和企业服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(1000));
        return HttpTrace.client(peer).requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    Account account(long id) {
        return get(USERS, users, "/internal/users/" + id,
                new ParameterizedTypeReference<Account>() {}, row -> row.validFor(id));
    }

    Company company(long id) {
        return get(COMPANIES, companies, "/internal/companies/" + id,
                new ParameterizedTypeReference<Company>() {}, row -> row.id() != null && row.id() == id
                        && row.status() != null && !row.status().isBlank());
    }

    List<Listing> listings() {
        return get(COMPANIES, companies, "/internal/companies",
                new ParameterizedTypeReference<List<Listing>>() {},
                rows -> rows.stream().allMatch(row -> row != null && row.isPublic()));
    }

    // Only transport or response failures fall back to a fresh database lookup.
    // A valid disabled status or revoked session is never replaced by cached data.
    private <T> T get(ServiceDiscovery.Service target, RestClient client, String path,
                      ParameterizedTypeReference<T> type, Predicate<T> valid) {
        String url = discovery.current(target);
        if (url == null || client == null) return null;
        try {
            T result = client.get().uri(url + path).retrieve().body(type);
            if (result != null && valid.test(result)) return result;
        } catch (RestClientException | IllegalArgumentException unavailable) {
            log.warn("{} lookup failed ({}), checking the database", target.name, unavailable.getClass().getSimpleName());
        }
        discovery.invalidate(target, url);
        return null;
    }
}
