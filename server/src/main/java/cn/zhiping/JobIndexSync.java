package cn.zhiping;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@EnableScheduling
class JobIndexSync {
    private static final Logger log = LoggerFactory.getLogger(JobIndexSync.class);
    private static final Duration HEALTH_CHECK_INTERVAL = Duration.ofSeconds(10);
    private static final String UPSERT = """
            insert into job_index_tasks (job_id) values (?)
            on duplicate key update revision=revision+1, attempts=0, next_attempt_at=current_timestamp, last_error=null
            """;

    private final JdbcTemplate db;
    private final JobSearchIndex index;
    private final TransactionTemplate workerTransaction;
    private volatile boolean ready;
    private boolean initialized;
    private int workerFailures;
    private Instant checkAt = Instant.EPOCH;
    private Instant resumeAt = Instant.EPOCH;

    JobIndexSync(JdbcTemplate db, JobSearchIndex index, PlatformTransactionManager transactions) {
        this.db = db;
        this.index = index;
        this.workerTransaction = new TransactionTemplate(transactions);
        this.workerTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    void enqueue(long jobId) {
        if (index.enabled()) {
            requireTransaction();
            db.update(UPSERT, jobId);
        }
    }

    void enqueueCompany(long companyId) {
        if (index.enabled()) {
            requireTransaction();
            var ids = db.queryForList("select id from jobs where company_id=? and status='OPEN' order by id",
                    Long.class, companyId);
            db.batchUpdate(UPSERT, ids.stream().map(id -> new Object[]{id}).toList());
        }
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("职位索引任务必须和业务变更在同一个事务中写入");
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void afterStartup() {
        ready = true;
    }

    boolean due() {
        return ready && index.enabled() && !Instant.now().isBefore(resumeAt)
                && !db.queryForList("select job_id from job_index_tasks where next_attempt_at <= current_timestamp limit 1",
                        Long.class).isEmpty();
    }

    @Scheduled(fixedDelayString = "${zhiping.index.recovery-ms:2000}")
    synchronized void poll() {
        if (!ready || !index.enabled() || Instant.now().isBefore(resumeAt)) {
            return;
        }
        try {
            workerTransaction.executeWithoutResult(status -> {
                // Serialize rebuilds and writes across instances without locking business rows during HTTP calls.
                db.queryForObject("select id from job_index_guard where id=1 for update", Long.class);
                ensureIndex();
                var tasks = db.query("""
                        select job_id,revision,attempts from job_index_tasks
                        where next_attempt_at <= current_timestamp order by next_attempt_at,job_id limit 4
                        """, (row, n) -> new Task(row.getLong("job_id"), row.getLong("revision"), row.getInt("attempts")));
                tasks.forEach(this::refresh);
            });
            workerFailures = 0;
        } catch (RuntimeException error) {
            int attempts = ++workerFailures;
            long delay = retryDelay(attempts);
            resumeAt = Instant.now().plusSeconds(delay);
            log.warn("职位索引同步暂时中断，第 {} 次失败，{} 秒后重试（{}）", attempts, delay,
                    error.getClass().getSimpleName());
        }
    }

    private void ensureIndex() {
        if (Instant.now().isBefore(checkAt)) {
            return;
        }
        if (!initialized || !index.exists()) {
            index.rebuild();
            initialized = true;
            log.info("职位搜索索引已完成全量同步");
        }
        checkAt = Instant.now().plus(HEALTH_CHECK_INTERVAL);
    }

    private void refresh(Task task) {
        try {
            index.refresh(task.jobId());
        } catch (RuntimeException error) {
            int attempts = task.attempts() + 1;
            long delay = retryDelay(attempts);
            String reason = error.getClass().getSimpleName();
            int changed = db.update("""
                    update job_index_tasks set attempts=?,next_attempt_at=timestampadd(second, ?, current_timestamp),last_error=?
                    where job_id=? and revision=?
                    """, attempts, delay, reason, task.jobId(), task.revision());
            if (changed != 0) {
                log.warn("职位 {} 索引同步失败，第 {} 次失败，{} 秒后可重试（{}）", task.jobId(), attempts, delay, reason);
            }
            return;
        }
        // A business transaction may have written a newer revision while Elasticsearch was handling the request.
        db.update("delete from job_index_tasks where job_id=? and revision=?", task.jobId(), task.revision());
    }

    private long retryDelay(int attempts) {
        return Math.min(300, 1L << Math.min(attempts, 9));
    }

    private record Task(long jobId, long revision, int attempts) {
    }
}
