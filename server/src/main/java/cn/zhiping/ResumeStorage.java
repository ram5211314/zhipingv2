package cn.zhiping;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import static cn.zhiping.ApiSupport.fail;

@Component
class ResumeStorage {
    static final int MAX_FILE_SIZE = 10 * 1024 * 1024;
    private static final long MAX_ACCOUNT_STORAGE = 50L * 1024 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(ResumeStorage.class);
    private static final String FILES = """
            select f.name, f.content_type, f.size, f.data, o.object_key
            from resume_files f left join resume_file_objects o on o.file_id = f.id
            """;
    private static final String APPLICATION_FILES = FILES + """
            join applications a on a.resume_file_id = f.id and a.candidate_id = f.candidate_id
            """;

    private final ApiSupport store;
    private final String bucket;
    private final S3Client s3;

    ResumeStorage(ApiSupport store,
                  @Value("${zhiping.s3.enabled:false}") boolean enabled,
                  @Value("${zhiping.s3.endpoint:}") String endpoint,
                  @Value("${zhiping.s3.region:us-east-1}") String region,
                  @Value("${zhiping.s3.access-key:}") String accessKey,
                  @Value("${zhiping.s3.secret-key:}") String secretKey,
                  @Value("${zhiping.s3.bucket:}") String bucket) {
        this.store = store;
        this.bucket = bucket;
        if (enabled && (endpoint.isBlank() || region.isBlank() || accessKey.isBlank()
                || secretKey.isBlank() || bucket.isBlank())) {
            throw new IllegalStateException("请配置简历对象存储的端点、区域、凭据和存储桶");
        }
        s3 = enabled ? client(endpoint, region, accessKey, secretKey) : null;
    }

    static S3Client client(String endpoint, String region, String accessKey, String secretKey) {
        return S3Client.builder().endpointOverride(URI.create(endpoint))
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(2))
                        .socketTimeout(Duration.ofSeconds(5)))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .overrideConfiguration(config -> config.apiCallAttemptTimeout(Duration.ofSeconds(5))
                        .apiCallTimeout(Duration.ofSeconds(12)))
                .build();
    }

    @PreDestroy
    void close() {
        if (s3 != null) s3.close();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    long save(long candidateId, String name, String contentType, byte[] data) {
        store.one("select id from accounts where id = ? for update", candidateId);
        long used = store.db.queryForObject("""
                select coalesce(sum(size), 0) from resume_files where candidate_id = ?
                """, Long.class, candidateId);
        if (used + data.length > MAX_ACCOUNT_STORAGE) {
            throw fail(HttpStatus.CONFLICT, "附件总容量超过 50 MB");
        }

        long id = store.insert("""
                insert into resume_files (candidate_id, name, content_type, size, data) values (?, ?, ?, ?, ?)
                """, candidateId, name, contentType, data.length, s3 == null ? data : new byte[0]);
        if (s3 != null) {
            String key = "resumes/" + UUID.randomUUID();
            store.db.update("insert into resume_file_objects (file_id, object_key) values (?, ?)", id, key);
            // A confirmed rollback leaves this object without a database reference.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        try {
                            s3.deleteObject(request -> request.bucket(bucket).key(key));
                        } catch (SdkException e) {
                            LOG.warn("简历附件事务回滚后无法删除存储对象，附件编号 {}，错误 {}",
                                    id, e.getClass().getSimpleName());
                        }
                    } else if (status == STATUS_UNKNOWN) {
                        LOG.warn("简历附件事务提交状态未知，需核对存储对象，附件编号 {}", id);
                    }
                }
            });
            try {
                s3.putObject(request -> request.bucket(bucket).key(key).contentType(contentType),
                        RequestBody.fromBytes(data));
            } catch (SdkException e) {
                LOG.warn("无法上传简历附件，附件编号 {}，错误 {}", id, e.getClass().getSimpleName());
                throw unavailable();
            }
        }
        return id;
    }

    Attachment owned(long id, long candidateId) {
        return read(FILES + "where f.id = ? and f.candidate_id = ?", id, candidateId);
    }

    Attachment candidateApplication(long id, long candidateId) {
        return read(APPLICATION_FILES + "where a.id = ? and a.candidate_id = ?", id, candidateId);
    }

    Attachment recruiterApplication(long id, long companyId) {
        return read(APPLICATION_FILES + "join jobs j on j.id = a.job_id where a.id = ? and j.company_id = ?",
                id, companyId);
    }

    private Attachment read(String sql, long id, long scopeId) {
        var rows = store.db.query(sql, (row, index) -> new StoredFile(row.getString("name"),
                row.getString("content_type"), row.getLong("size"), row.getBytes("data"), row.getString("object_key")),
                id, scopeId);
        if (rows.isEmpty()) throw fail(HttpStatus.NOT_FOUND, "找不到该简历附件");
        var file = rows.getFirst();
        byte[] bytes = file.key() == null ? file.inlineData() : readObject(file.key(), file.size());
        return new Attachment(file.name(), file.type(), bytes);
    }

    private byte[] readObject(String key, long size) {
        if (s3 == null || size <= 0 || size > MAX_FILE_SIZE) throw unavailable();
        try (var stream = s3.getObject(request -> request.bucket(bucket).key(key))) {
            Long length = stream.response().contentLength();
            if (length != null && length != size) {
                stream.abort();
                throw unavailable();
            }
            byte[] data = stream.readNBytes((int) size + 1);
            if (data.length != size) {
                stream.abort();
                throw unavailable();
            }
            return data;
        } catch (SdkException | IOException e) {
            LOG.warn("无法读取简历附件，错误 {}", e.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private static RuntimeException unavailable() {
        return fail(HttpStatus.SERVICE_UNAVAILABLE, "简历附件存储暂不可用，请稍后重试");
    }

    record Attachment(String name, String type, byte[] bytes) {}

    private record StoredFile(String name, String type, long size, byte[] inlineData, String key) {}
}
