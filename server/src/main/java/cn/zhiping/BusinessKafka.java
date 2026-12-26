package cn.zhiping;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.atomic.AtomicBoolean;

@Configuration(proxyBeanMethods = false)
@Profile("kafka")
class BusinessKafka {
    private static final Logger log = LoggerFactory.getLogger(BusinessKafka.class);
    private static final String TOPIC = "zhiping.business.tasks.v1";
    private final JdbcTemplate db;
    private final KafkaTemplate<Object, Object> kafka;
    private final JobIndexSync index;
    private final TransactionTemplate transaction;
    private final NotificationClient notifications;
    private final AtomicBoolean firstIndexTrigger = new AtomicBoolean(true);

    BusinessKafka(JdbcTemplate db, KafkaTemplate<Object, Object> kafka,
                  JobIndexSync index, PlatformTransactionManager manager, NotificationClient notifications) {
        this.notifications = notifications;
        this.db = db;
        this.kafka = kafka;
        this.index = index;
        this.transaction = new TransactionTemplate(manager);
    }

    @Bean
    NewTopic businessTaskTopic() {
        return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
    }

    @Scheduled(fixedDelay = 2000)
    void publish() {
        // All publishers read committed business tasks. A missing broker ack cannot lose work.
        try {
            if (index.due()) kafka.send(TOPIC, "index", "refresh");
            var ids = db.queryForList("""
                    select id from notice_tasks where next_publish_at <= current_timestamp
                    order by next_publish_at,id limit 32
                    """, Long.class);
            for (long id : ids) {
                int claimed = db.update("""
                        update notice_tasks set next_publish_at=timestampadd(second,15,current_timestamp)
                        where id=? and next_publish_at <= current_timestamp
                        """, id);
                if (claimed == 1) kafka.send(TOPIC, "notice", Long.toString(id));
            }
        } catch (RuntimeException error) {
            log.warn("Business tasks remain queued for retry ({})", error.getClass().getSimpleName());
        }
    }

    @KafkaListener(topics = TOPIC, groupId = "zhiping-business-tasks-v1")
    void consume(ConsumerRecord<String, String> event) {
        if ("index".equals(event.key()) && "refresh".equals(event.value())) {
            // Coalesce changes and always fetch the current revision, even for delayed events.
            if (index.due()) {
                index.poll();
                if (firstIndexTrigger.getAndSet(false)) log.info("Processed Kafka job index trigger");
            }
            return;
        }
        if (!"notice".equals(event.key()) || event.value() == null) return;
        long id;
        try {
            id = Long.parseLong(event.value());
        } catch (NumberFormatException ignored) {
            return;
        }
        if (notifications.enabled()) {
            // Only the delivery service removes a pending row. Publication retries after 15s.
            notifications.deliver(id);
            return;
        }
        transaction.executeWithoutResult(status -> {
            // Dequeue and deliver atomically. A replay sees no task after the first commit.
            if (db.queryForList("select id from notice_tasks where id=? for update", Long.class, id).isEmpty()) return;
            db.update("""
                    insert into notices (account_id,content,created_at)
                    select account_id,content,created_at from notice_tasks where id=?
                    """, id);
            db.update("delete from notice_tasks where id=?", id);
        });
    }
}
