package cn.zhiping;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.server.ResponseStatusException;

@Configuration(proxyBeanMethods = false)
@Profile("kafka")
@EnableKafka
@EnableScheduling
class ParseKafka {
    private static final Logger log = LoggerFactory.getLogger(ParseKafka.class);
    private static final String TOPIC = "${ZHIPING_PARSE_TOPIC:zhiping.resume.parse.v1}";
    private static final String GROUP = "${ZHIPING_PARSE_GROUP:zhiping-resume-parser-v1}";

    private final ParseTasks tasks;
    private final AiApi ai;
    private final KafkaTemplate<Object, Object> kafka;
    private final String topic;

    ParseKafka(ParseTasks tasks, AiApi ai, KafkaTemplate<Object, Object> kafka, @Value(TOPIC) String topic) {
        this.tasks = tasks;
        this.ai = ai;
        this.kafka = kafka;
        this.topic = topic;
    }

    @Bean
    NewTopic resumeParseTopic() {
        return TopicBuilder.name(topic).build();
    }

    @Scheduled(fixedDelayString = "${zhiping.parse.publish-interval-ms:1000}")
    void publish() {
        long now = System.currentTimeMillis();
        tasks.recover(now);
        for (var id : tasks.awaitingPublication(now)) {
            var token = tasks.claimPublication(id, System.currentTimeMillis());
            if (token == null) continue;
            try {
                kafka.send(topic, id, id).whenComplete((ack, failure) -> {
                    if (failure != null) return;
                    try {
                        tasks.markPublished(id, token);
                    } catch (RuntimeException ignored) {
                        log.warn("Could not record resume parse broker acknowledgment. Publication will be retried.");
                    }
                });
            } catch (RuntimeException ignored) {
                // A broker outage can also fail send synchronously. The lease gates the next attempt.
                log.warn("Resume parse broker unavailable. Publication will be retried.");
                break;
            }
        }
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP)
    void consume(ConsumerRecord<String, String> event) {
        String id = event.key();
        if (id == null || !id.equals(event.value())) return;
        var work = tasks.claimWork(id);
        if (work == null) return;

        JsonNode result;
        // Use the original committed trace even if Kafka replays the task after a restart.
        try (var trace = new HttpTrace.Scope(work.requestId())) {
            result = ai.parseUploaded(work);
        } catch (ResponseStatusException e) {
            var status = e.getStatusCode();
            if (status.equals(HttpStatus.NOT_FOUND)) {
                tasks.fail(work, false, "找不到该简历附件");
            } else if (status.equals(HttpStatus.UNPROCESSABLE_ENTITY)) {
                tasks.fail(work, false, e.getReason());
            } else {
                tasks.fail(work, true, "暂时无法解析附件，请稍后重新提交");
            }
            return;
        }
        tasks.succeed(work, result);
    }
}
