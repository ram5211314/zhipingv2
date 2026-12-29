package cn.zhiping;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class JobVectors {
    static final int DIMENSIONS = 512;
    static final int BATCH = 16;
    private static final String MODEL = "BAAI/bge-small-zh-v1.5@7999e1d3359715c523056ef9478215996d62a620";
    private final RestClient client;

    JobVectors(@Value("${ZHIPING_AI_URL:http://127.0.0.1:8091}") String url,
               @Value("${ZHIPING_SERVICE_TOKEN:}") String token) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(3));
        var builder = HttpTrace.client("ai").baseUrl(url).requestFactory(factory)
                .defaultHeader("X-Zhiping-Service", "recruitment");
        if (!token.isBlank()) builder.defaultHeader("X-Zhiping-Service-Token", token);
        client = builder.build();
    }

    record Hit(String key, double similarity) {}
    private record Response(String model, float[][] vectors) {}

    static String text(Map<String, Object> row) {
        String value = String.join("。", List.of("title", "skills", "description", "requirements").stream()
                .map(field -> Objects.toString(row.get(field), "")).toList());
        return value.substring(0, value.offsetByCodePoints(0, Math.min(700, value.codePointCount(0, value.length()))));
    }

    static String key(String text) {
        return UUID.nameUUIDFromBytes((MODEL + "\n" + text).getBytes(StandardCharsets.UTF_8)).toString();
    }

    float[] query(String query) {
        return encode(List.of(query), true)[0];
    }

    float[][] encode(List<String> texts, boolean query) {
        var response = client.post().uri("/embeddings").body(Map.of("texts", texts, "query", query))
                .retrieve().body(Response.class);
        if (response == null || !MODEL.equals(response.model()) || response.vectors() == null
                || response.vectors().length != texts.size()) {
            throw new IllegalStateException("Unexpected embedding response");
        }
        for (var vector : response.vectors()) {
            if (vector == null || vector.length != DIMENSIONS || !(Math.abs(dot(vector, vector) - 1) < .001)) {
                throw new IllegalStateException("Invalid embedding");
            }
        }
        return response.vectors();
    }

    Map<Long, Hit> local(String query, List<Map<String, Object>> rows) {
        // A local demo has no persistent vector index. Never scan a large catalogue on the request thread.
        if (rows.size() > 96) throw new IllegalStateException("Local semantic search capacity exceeded");
        var hits = new HashMap<Long, Hit>();
        var target = query(query);
        for (int start = 0; start < rows.size(); start += BATCH) {
            var page = rows.subList(start, Math.min(start + BATCH, rows.size()));
            var texts = page.stream().map(JobVectors::text).toList();
            var vectors = encode(texts, false);
            for (int i = 0; i < page.size(); i++) {
                long id = ((Number) page.get(i).get("id")).longValue();
                hits.put(id, new Hit(key(texts.get(i)), dot(target, vectors[i])));
            }
        }
        return hits;
    }

    private static double dot(float[] a, float[] b) {
        double value = 0;
        for (int i = 0; i < DIMENSIONS; i++) value += a[i] * b[i];
        return value;
    }
}
