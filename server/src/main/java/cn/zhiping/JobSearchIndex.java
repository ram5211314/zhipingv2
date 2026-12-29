package cn.zhiping;

import cn.zhiping.jobs.core.JobQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class JobSearchIndex {
    private static final String ALIAS = "/zhiping-public-jobs";
    private static final String INDEX = ALIAS + "-v1";
    private static final int PAGE_SIZE = 200;
    private static final Duration SEARCH_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REBUILD_TIMEOUT = Duration.ofSeconds(20);
    private static final String INDEXABLE = cn.zhiping.jobs.core.JobQuery.PUBLIC_JOBS;
    private static final List<String> FILTERS = List.of("city", "district", "experience", "education",
            "channel", "category", "company_id");
    private final JobVectors vectors;
    private long afterVectorId;
    private long retryVectorsAt;

    private final String url;
    private final ApiSupport store;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(750)).build();
    private volatile boolean ready;

    JobSearchIndex(ApiSupport store, ObjectMapper json, JobVectors vectors, @Value("${ZHIPING_SEARCH_URL:}") String url) {
        this.store = store;
        this.vectors = vectors;
        this.json = json;
        this.url = url.strip().replaceAll("/+$", "");
    }

    boolean enabled() {
        return !url.isBlank();
    }

    boolean exists() {
        return enabled() && exists("/_alias" + ALIAS);
    }

    synchronized void rebuild() {
        ready = false;
        if (!exists()) {
            if (exists(INDEX)) {
                checked(send("PUT", INDEX + "/_alias" + ALIAS, null, REBUILD_TIMEOUT));
            } else {
                var fields = new HashMap<String, Object>();
                fields.put("id", Map.of("type", "long"));
                fields.put("generation", Map.of("type", "keyword"));
                for (var field : JobSearchTerms.FIELDS) {
                    fields.put(field.name(), Map.of("type", "keyword", "doc_values", false));
                }
                var definition = Map.of("settings", Map.of("number_of_shards", 1, "number_of_replicas", 0),
                        "mappings", Map.of("dynamic", "strict", "properties", fields),
                        "aliases", Map.of(ALIAS.substring(1), Map.of()));
                checked(send("PUT", INDEX, encode(definition), REBUILD_TIMEOUT));
            }
        }
        // Add fields in place so an existing v1 volume can keep serving its public alias.
        var properties = new HashMap<String, Object>();
        properties.put("embedding", Map.of("type", "dense_vector", "dims", JobVectors.DIMENSIONS,
                "index", true, "index_options", Map.of("type", "hnsw"), "similarity", "cosine"));
        properties.put("embeddingKey", Map.of("type", "keyword", "index", false, "doc_values", false));
        FILTERS.forEach(name -> properties.put("filter_" + name, Map.of("type", "keyword")));
        checked(send("PUT", ALIAS + "/_mapping", encode(Map.of("properties", properties)), REBUILD_TIMEOUT));
        String generation = UUID.randomUUID().toString();
        long after = 0;
        while (true) {
            var rows = store.rows(INDEXABLE + " and j.id > ? order by j.id limit ?", after, PAGE_SIZE);
            if (rows.isEmpty()) {
                break;
            }
            var bulk = new StringBuilder();
            for (var row : rows) {
                after = id(row);
                bulk.append(encode(Map.of("index", Map.of("_id", Long.toString(after))))).append('\n');
                bulk.append(encode(document(row, generation))).append('\n');
            }
            var result = checked(send("POST", ALIAS + "/_bulk?require_alias=true", bulk.toString(), REBUILD_TIMEOUT,
                    "application/x-ndjson"));
            if (!result.has("errors") || result.path("errors").asBoolean()) {
                throw new IllegalStateException("Elasticsearch bulk indexing failed");
            }
        }
        checked(send("POST", ALIAS + "/_refresh", null, REBUILD_TIMEOUT));
        var query = Map.of("query", Map.of("bool", Map.of("must_not", Map.of("term", Map.of("generation", generation)))));
        var cleanup = checked(send("POST", ALIAS + "/_delete_by_query?refresh=true", encode(query), REBUILD_TIMEOUT));
        if (cleanup.path("timed_out").asBoolean() || cleanup.path("version_conflicts").asLong() > 0
                || !cleanup.path("failures").isEmpty()) {
            throw new IllegalStateException("Elasticsearch index cleanup failed");
        }
        ready = true;
    }

    synchronized void refresh(long jobId) {
        var rows = store.rows(INDEXABLE + " and j.id = ?", jobId);
        if (rows.isEmpty()) {
            var response = send("DELETE", ALIAS + "/_doc/" + jobId + "?refresh=wait_for", null, WRITE_TIMEOUT);
            if (response.statusCode() == 404 && "not_found".equals(read(response.body()).path("result").asText())) {
                return;
            }
            checked(response);
        } else {
            checked(send("PUT", ALIAS + "/_doc/" + jobId + "?require_alias=true&refresh=wait_for",
                    encode(document(rows.getFirst(), "refresh")), WRITE_TIMEOUT));
        }
    }

    List<Long> find(List<List<String>> groups) {
        if (!ready) {
            throw new IllegalStateException("Elasticsearch index is being initialized");
        }
        var must = new ArrayList<Object>();
        for (var group : groups) {
            var should = new ArrayList<Object>();
            for (var field : JobSearchTerms.FIELDS) {
                for (String term : group) {
                    should.add(JobSearchTerms.han(term)
                            ? Map.of("wildcard", Map.of(field.name(), "*" + term + "*"))
                            : Map.of("term", Map.of(field.name(), term)));
                }
            }
            must.add(Map.of("bool", Map.of("should", should, "minimum_should_match", 1)));
        }
        var request = new HashMap<String, Object>();
        request.put("query", must.isEmpty() ? Map.of("match_all", Map.of()) : Map.of("bool", Map.of("filter", must)));
        request.put("size", PAGE_SIZE);
        request.put("_source", false);
        request.put("track_total_hits", false);
        request.put("sort", List.of(Map.of("id", "asc")));
        var ids = new ArrayList<Long>();
        while (true) {
            var page = checked(send("POST", ALIAS + "/_search?allow_partial_search_results=false",
                    encode(request), SEARCH_TIMEOUT));
            var hits = page.path("hits").path("hits");
            if (!hits.isArray() || page.path("timed_out").asBoolean()) {
                throw new IllegalStateException("Elasticsearch search did not complete");
            }
            for (var hit : hits) {
                ids.add(Long.parseLong(hit.path("_id").asText()));
            }
            if (hits.size() < PAGE_SIZE) {
                return ids;
            }
            request.put("search_after", List.of(ids.getLast()));
        }
    }

    Map<Long, JobVectors.Hit> semantic(float[] target, JobQuery filters) {
        var terms = new ArrayList<Object>();
        Object[] values = {filters.city(), filters.district(), filters.experience(), filters.education(),
                filters.channel(), filters.category(), filters.companyId() == null || filters.companyId() == 0
                        ? null : filters.companyId()};
        for (int i = 0; i < values.length; i++) {
            if (values[i] != null && !values[i].toString().isEmpty()) {
                terms.add(Map.of("term", Map.of("filter_" + FILTERS.get(i), values[i].toString())));
            }
        }
        var knn = Map.of("field", "embedding", "query_vector", target, "k", 40, "num_candidates", 120,
                "filter", Map.of("bool", Map.of("filter", terms)));
        var hits = vectorSearch(Map.of("knn", knn, "size", 40, "_source", List.of("embeddingKey")));
        var result = new HashMap<Long, JobVectors.Hit>();
        for (var hit : hits) {
            double similarity = 2 * hit.path("_score").asDouble() - 1;
            result.put(Long.parseLong(hit.path("_id").asText()),
                    new JobVectors.Hit(hit.path("_source").path("embeddingKey").asText(), similarity));
        }
        return result;
    }

    private JsonNode vectorSearch(Object request) {
        var response = checked(send("POST", ALIAS + "/_search?allow_partial_search_results=false",
                encode(request), SEARCH_TIMEOUT));
        var hits = response.path("hits").path("hits");
        if (response.path("timed_out").asBoolean() || !hits.isArray()) {
            throw new IllegalStateException("Incomplete vector search");
        }
        return hits;
    }

    // Missing vectors remain discoverable after crashes. Never hold a business transaction during inference.
    @Scheduled(fixedDelay = 2000)
    void completeVectors() {
        if (!ready || System.currentTimeMillis() < retryVectorsAt) return;
        try {
            fillBatch();
        } catch (RuntimeException error) {
            retryVectorsAt = System.currentTimeMillis() + 10000;
            LoggerFactory.getLogger(JobSearchIndex.class).warn("向量补齐失败，稍后重试（{}）",
                    error.getClass().getSimpleName());
        }
    }

    private void fillBatch() {
        var missing = Map.of("must_not", Map.of("exists", Map.of("field", "embedding")),
                "filter", Map.of("range", Map.of("id", Map.of("gt", afterVectorId))));
        var hits = vectorSearch(Map.of("query", Map.of("bool", missing), "size", JobVectors.BATCH,
                "sort", List.of(Map.of("id", "asc")), "seq_no_primary_term", true, "_source", List.of("embeddingKey")));
        if (hits.isEmpty()) {
            afterVectorId = 0;
            return;
        }
        var actions = new ArrayList<String>();
        var texts = new ArrayList<String>();
        var ids = new ArrayList<Long>();
        hits.forEach(hit -> ids.add(Long.parseLong(hit.path("_id").asText())));
        var placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var current = new HashMap<Long, String>();
        for (var row : store.rows(INDEXABLE + " and j.id in (" + placeholders + ")", ids.toArray())) {
            current.put(id(row), JobVectors.text(row));
        }
        long last = 0;
        for (var hit : hits) {
            last = Long.parseLong(hit.path("_id").asText());
            var text = current.get(last);
            if (text == null || !JobVectors.key(text).equals(hit.path("_source").path("embeddingKey").asText())) continue;
            // Optimistic concurrency prevents a delayed result from changing a newer or deleted job.
            actions.add(encode(Map.of("update", Map.of("_id", Long.toString(last),
                    "if_seq_no", hit.get("_seq_no").asLong(), "if_primary_term", hit.get("_primary_term").asLong()))));
            texts.add(text);
        }
        if (!texts.isEmpty()) {
            var data = vectors.encode(texts, false);
            var bulk = new StringBuilder();
            for (int i = 0; i < actions.size(); i++) {
                bulk.append(actions.get(i)).append('\n');
                bulk.append(encode(Map.of("doc", Map.of("embedding", data[i])))).append('\n');
            }
            var result = checked(send("POST", ALIAS + "/_bulk?refresh=true&require_alias=true", bulk.toString(),
                    WRITE_TIMEOUT, "application/x-ndjson"));
            for (var item : result.path("items")) {
                int status = item.path("update").path("status").asInt();
                if (status / 100 != 2 && status != 409 && status != 404) {
                    throw new IllegalStateException("Vector update failed");
                }
            }
        }
        afterVectorId = hits.size() == JobVectors.BATCH ? last : 0;
    }

    private Map<String, Object> document(Map<String, Object> row, String generation) {
        var document = new HashMap<String, Object>(JobSearchTerms.document(row));
        document.put("id", id(row));
        document.put("generation", generation);
        document.put("embeddingKey", JobVectors.key(JobVectors.text(row)));
        for (String name : FILTERS) {
            if (row.get(name) != null) document.put("filter_" + name, row.get(name).toString());
        }
        return document;
    }

    private static long id(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    private boolean exists(String path) {
        var response = send("HEAD", path, null, SEARCH_TIMEOUT);
        if (response.statusCode() == 404) {
            return false;
        }
        checked(response);
        return true;
    }

    private HttpResponse<String> send(String method, String path, String body, Duration timeout) {
        return send(method, path, body, timeout, "application/json");
    }

    private HttpResponse<String> send(String method, String path, String body, Duration timeout, String contentType) {
        var span = new HttpTrace.Span(HttpTrace.current(), method, "search");
        String route = path.contains("/_search") ? "/_search" : "/index";
        try {
            var request = HttpRequest.newBuilder(URI.create(url + path)).timeout(timeout)
                    .header("X-Request-Id", span.id)
                    .header("Content-Type", contentType).method(method, body == null
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            span.finish(route, response.statusCode(), null);
            return response;
        } catch (InterruptedException e) {
            span.finish(route, 499, "cancelled");
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Elasticsearch request interrupted", e);
        } catch (IOException e) {
            span.failed(route, e);
            throw new IllegalStateException("Elasticsearch request failed", e);
        }
    }

    private JsonNode checked(HttpResponse<String> response) {
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Elasticsearch responded with HTTP " + response.statusCode());
        }
        return read(response.body());
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (IOException e) {
            throw new IllegalStateException("Invalid Elasticsearch response", e);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException("Could not encode Elasticsearch request", e);
        }
    }
}
