package cn.zhiping;

import cn.zhiping.fairs.core.FairStore;
import cn.zhiping.fairs.core.FairStore.*;
import cn.zhiping.fairs.core.FairQueries;
import cn.zhiping.fairs.core.FairQueries.Fair;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import static cn.zhiping.ServiceDiscovery.Service.FAIRS;

@Component
class FairService {
    record Reply<T>(T value, String source) {}
    private record Rejection(String message) {}
    private static final Logger LOG = LoggerFactory.getLogger(FairService.class);
    private static final ParameterizedTypeReference<List<Fair>> LIST = new ParameterizedTypeReference<>() {};
    private final ServiceDiscovery discovery;
    private final RestClient client;
    private final FairStore local;

    FairService(JdbcTemplate db, PlatformTransactionManager manager, Environment env, ServiceDiscovery discovery,
                ObjectMapper mapper, @Value("${zhiping.fairs.token:}") String token) {
        this.discovery = discovery;
        local = new FairStore(db, manager, mapper, env.matchesProfiles("mysql"));
        if (!discovery.enabled()) {
            client = null;
            return;
        }
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请配置招聘会服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(2));
        client = HttpTrace.client("fairs").requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    Reply<List<Map<String, Object>>> list(Actor actor) {
        return call(url -> {
            List<Fair> rows;
            if (url == null) rows = local.list(actor);
            else if (actor == null) rows = client.get().uri(url).retrieve().body(LIST);
            else rows = client.post().uri(url + "/list").body(actor).retrieve().body(LIST);
            check(FairQueries.valid(rows, actor));
            return rows.stream().map(Fair::view).toList();
        });
    }

    Reply<Result> save(Save save) {
        return call(url -> {
            var result = url == null ? local.save(save)
                    : client.post().uri(url + "/save").body(save).retrieve().body(Result.class);
            check(result != null && result.id() > 0 && (save.id() == null || save.id() == result.id()));
            return result;
        });
    }

    Reply<Result> join(Registration registration) {
        return call(url -> {
            var result = url == null ? local.join(registration)
                    : client.post().uri(url + "/join").body(registration).retrieve().body(Result.class);
            check(result != null && result.id() == registration.fairId());
            return result;
        });
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("招聘会查询范围或结果无效");
    }

    private <T> Reply<T> call(Function<String, T> operation) {
        var url = discovery.current(FAIRS);
        if (client != null && url != null) {
            try {
                return new Reply<>(operation.apply(url + "/internal/fairs"), "fairs-service");
            } catch (HttpClientErrorException rejected) {
                // Business refusals and failed authentication must never cause a second write.
                if (rejected.getStatusCode().value() == 401) {
                    throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "招聘会服务暂不可用");
                }
                var error = rejected.getResponseBodyAs(Rejection.class);
                throw ApiSupport.fail(HttpStatus.valueOf(rejected.getStatusCode().value()),
                        error == null || error.message() == null ? "无法处理招聘会请求" : error.message());
            } catch (RestClientException | IllegalArgumentException unavailable) {
                LOG.warn("Fair request failed ({}), retrying locally", unavailable.getClass().getSimpleName());
                discovery.invalidate(FAIRS, url);
            }
        }
        // Local commands use the same unique key and row locks even if a remote reply was lost after commit.
        try {
            return new Reply<>(operation.apply(null), "database");
        } catch (IllegalArgumentException invalid) {
            throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "招聘会数据暂不可用");
        }
    }
}
