package cn.zhiping;

import cn.zhiping.resumes.core.ResumeQueries;
import cn.zhiping.resumes.core.ResumeQueries.Current;
import cn.zhiping.resumes.core.ResumeQueries.FileInfo;
import cn.zhiping.resumes.core.ResumeQueries.Snapshot;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import static cn.zhiping.ServiceDiscovery.Service.RESUMES;

@Component
class ResumeReader {
    record Read<T>(T value, String source) {}
    private static final Logger LOG = LoggerFactory.getLogger(ResumeReader.class);
    private static final ParameterizedTypeReference<List<Snapshot>> SNAPSHOTS = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<FileInfo>> FILES = new ParameterizedTypeReference<>() {};
    private final ResumeQueries local;
    private final ServiceDiscovery discovery;
    private final RestClient client;

    ResumeReader(JdbcTemplate db, ServiceDiscovery discovery, @Value("${zhiping.resumes.token:}") String token) {
        this.local = new ResumeQueries(db);
        this.discovery = discovery;
        if (!discovery.enabled()) {
            client = null;
            return;
        }
        if (token.isBlank() || token.length() < 32) throw new IllegalStateException("请配置简历服务令牌");
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(1));
        client = HttpTrace.client("resumes").requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    Current inTransaction(long owner) {
        // A remote connection cannot see a version just saved in the caller's transaction.
        return local.current(owner);
    }

    Read<Current> current(long owner) {
        return read(url -> {
            var row = url == null ? local.current(owner)
                    : client.get().uri(url + "/" + owner).retrieve().body(Current.class);
            require(row != null && row.candidateId() == owner && row.version() != null && row.content() != null);
            require(row.version() == 0 ? row.content().isEmpty() && row.updatedAt() == null
                    : row.version() > 0 && row.updatedAt() != null && !row.content().isBlank());
            return row;
        });
    }

    Read<List<FileInfo>> files(long owner) {
        return read(url -> {
            var rows = url == null ? local.files(owner)
                    : client.get().uri(url + "/" + owner + "/files").retrieve().body(FILES);
            require(rows != null);
            var seen = new HashSet<Long>();
            for (var row : rows) {
                require(row != null && row.candidateId() == owner && row.id() > 0 && seen.add(row.id())
                        && row.name() != null && !row.name().isBlank() && row.size() > 0
                        && row.size() <= ResumeStorage.MAX_FILE_SIZE);
            }
            return rows;
        });
    }

    Read<Map<Long, Snapshot>> snapshots(long company, List<Map<String, Object>> applications) {
        return read(url -> {
            var result = new HashMap<Long, Snapshot>();
            for (int first = 0; first < applications.size(); first += ResumeQueries.BATCH_SIZE) {
                var batch = applications.subList(first, Math.min(first + ResumeQueries.BATCH_SIZE, applications.size()));
                var expected = new HashMap<Long, Map<String, Object>>();
                for (var row : batch) expected.put(id(row, "id"), row);
                var ids = List.copyOf(expected.keySet());
                var rows = url == null ? local.snapshots(company, ids) : client.post()
                        .uri(url + "/companies/" + company + "/snapshots").body(ids).retrieve().body(SNAPSHOTS);
                require(rows != null && rows.size() == ids.size());
                for (var snapshot : rows) {
                    require(snapshot != null && snapshot.companyId() == company);
                    var row = expected.remove(snapshot.applicationId());
                    require(row != null && id(row, "company_id") == company
                            && id(row, "candidate_id") == snapshot.candidateId() && id(row, "job_id") == snapshot.jobId()
                            && Objects.equals(row.get("resume_version"), snapshot.version())
                            && Objects.equals(row.get("file_id"), snapshot.fileId())
                            && (snapshot.fileId() == null ? snapshot.fileName() == null
                                    : snapshot.fileName() != null && !snapshot.fileName().isBlank())
                            && snapshot.content() != null);
                    result.put(snapshot.applicationId(), snapshot);
                }
            }
            return result;
        });
    }

    private static long id(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("简历查询结果与请求范围不符");
    }

    private <T> Read<T> read(Function<String, T> query) {
        String url = discovery.current(RESUMES);
        if (client != null && url != null) {
            try {
                return new Read<>(query.apply(url + "/internal/resumes"), "resumes-service");
            } catch (HttpClientErrorException denied) {
                // An explicit refusal is not a transport failure.
                throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "简历查询暂不可用");
            } catch (RestClientException | IllegalArgumentException e) {
                LOG.warn("Resume lookup failed ({}), rechecking locally", e.getClass().getSimpleName());
                discovery.invalidate(RESUMES, url);
            }
        }
        try {
            // Restart all batches with the original authenticated scope.
            return new Read<>(query.apply(null), "database");
        } catch (IllegalArgumentException inconsistent) {
            throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "无法确认简历归属，请刷新后重试");
        }
    }
}
