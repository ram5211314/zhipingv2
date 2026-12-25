package cn.zhiping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class JobSearchIndex {
    private static final String ALIAS = "/zhiping-public-jobs";
    private static final String INDEX = ALIAS + "-v1";
    private static final int PAGE_SIZE = 200;
    private static final Duration SEARCH_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REBUILD_TIMEOUT = Duration.ofSeconds(20);
    private static final String INDEXABLE = RecruitmentApi.JOBS + " where " + RecruitmentApi.PUBLIC_JOB;

    private final String url;
    private final ApiSupport store;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(750)).build();
    private volatile boolean ready;

    JobSearchIndex(ApiSupport store, ObjectMapper json, @Value("${ZHIPING_SEARCH_URL:}") String url) {
        this.store = store;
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

    private Map<String, Object> document(Map<String, Object> row, String generation) {
        var document = new HashMap<String, Object>(JobSearchTerms.document(row));
        document.put("id", id(row));
        document.put("generation", generation);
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
        try {
            var request = HttpRequest.newBuilder(URI.create(url + path)).timeout(timeout)
                    .header("Content-Type", contentType).method(method, body == null
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Elasticsearch request interrupted", e);
        } catch (IOException e) {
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
