package cn.zhiping;

import cn.zhiping.applications.core.ApplicationCommands;
import cn.zhiping.applications.core.ApplicationCommands.*;
import cn.zhiping.applications.core.ApplicationQueries;
import cn.zhiping.applications.core.ApplicationQueries.Applicant;
import cn.zhiping.applications.core.ApplicationQueries.Candidate;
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
import static cn.zhiping.ServiceDiscovery.Service.APPLICATIONS;

@Component
class ApplicationService {
    record Reply<T>(T value, String source) {}
    private record Rejection(String message) {}
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationService.class);
    private static final ParameterizedTypeReference<List<Candidate>> CANDIDATES = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Applicant>> APPLICANTS = new ParameterizedTypeReference<>() {};
    private final ServiceDiscovery discovery;
    private final RestClient client;
    private final ApplicationQueries reads;
    private final ApplicationCommands writes;

    ApplicationService(JdbcTemplate db, PlatformTransactionManager manager, Environment env, ServiceDiscovery discovery,
                       @Value("${zhiping.applications.token:}") String token) {
        this.discovery = discovery;
        this.reads = new ApplicationQueries(db);
        this.writes = new ApplicationCommands(db, manager, env.matchesProfiles("mysql"), env.matchesProfiles("kafka"));
        if (!discovery.enabled()) {
            client = null;
            return;
        }
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请配置投递服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(2));
        client = HttpTrace.client("applications").requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    Reply<List<Map<String, Object>>> candidates(long owner) {
        return call(url -> {
            var rows = url == null ? reads.candidates(owner)
                    : client.get().uri(url + "/candidates/" + owner).retrieve().body(CANDIDATES);
            check(ApplicationQueries.validCandidates(rows, owner));
            return rows.stream().map(Candidate::view).toList();
        });
    }

    Reply<List<Map<String, Object>>> applicants(long company, String status, Long jobId) {
        if (!status.isEmpty() && !ApplicationCommands.STATUSES.contains(status)) {
            throw ApiSupport.fail(HttpStatus.BAD_REQUEST, "投递状态无效");
        }
        if (jobId != null && jobId <= 0) throw ApiSupport.fail(HttpStatus.BAD_REQUEST, "职位编号无效");
        return call(url -> {
            String filters = "?status=" + status + (jobId == null ? "" : "&jobId=" + jobId);
            var rows = url == null ? reads.applicants(company, status, jobId)
                    : client.get().uri(url + "/companies/" + company + filters).retrieve().body(APPLICANTS);
            check(ApplicationQueries.validApplicants(rows, company, status, jobId));
            return rows.stream().map(Applicant::view).toList();
        });
    }

    Reply<Result> submit(Submission submission) {
        return call(url -> {
            var result = url == null ? writes.submit(submission)
                    : client.post().uri(url + "/submit").body(submission).retrieve().body(Result.class);
            check(result != null && result.id() > 0 && result.status() != null && ApplicationCommands.STATUSES.contains(result.status()));
            return result;
        });
    }

    Reply<Result> advance(Progress progress) {
        return call(url -> {
            var result = url == null ? writes.advance(progress)
                    : client.post().uri(url + "/advance").body(progress).retrieve().body(Result.class);
            check(result != null && result.id() == progress.applicationId() && progress.status().equals(result.status()));
            return result;
        });
    }

    ApplicationCommands interviewTransaction() {
        return writes;
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("投递查询范围或结果无效");
    }

    private <T> Reply<T> call(Function<String, T> operation) {
        var url = discovery.current(APPLICATIONS);
        if (client != null && url != null) {
            try {
                return new Reply<>(operation.apply(url + "/internal/applications"), "applications-service");
            } catch (HttpClientErrorException rejected) {
                // Business refusals and failed authentication must never cause a second write.
                if (rejected.getStatusCode().value() == 401) {
                    throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "投递服务暂不可用");
                }
                var error = rejected.getResponseBodyAs(Rejection.class);
                throw ApiSupport.fail(HttpStatus.valueOf(rejected.getStatusCode().value()),
                        error == null || error.message() == null ? "无法处理投递请求" : error.message());
            } catch (RestClientException | IllegalArgumentException unavailable) {
                LOG.warn("Application request failed ({}), retrying locally", unavailable.getClass().getSimpleName());
                discovery.invalidate(APPLICATIONS, url);
            }
        }
        // Local commands use the same unique key and row locks even if a remote reply was lost after commit.
        try {
            return new Reply<>(operation.apply(null), "database");
        } catch (IllegalArgumentException invalid) {
            throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "投递数据暂不可用");
        }
    }
}
