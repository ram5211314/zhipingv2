package cn.zhiping;

import cn.zhiping.jobs.core.JobQuery;
import cn.zhiping.resumes.core.ResumeQueries.Current;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static cn.zhiping.ApiSupport.fail;

/** Private, request-scoped retrieval. No resume text or vector is added to the public index. */
@Component
final class ResumeRecommendations {
    private static final Set<String> INPUT = Set.of("city", "district", "experience", "education", "category", "channel", "generate");
    private static final int SHORTLIST = 8;
    private static final int LIMIT = 3;
    // Resume passages are more verbose than search terms. Keep weak neighbours out of private reports.
    private static final double MIN_SIMILARITY = .48;
    private static final double MAX_GAP = .02;
    private static final Pattern OMIT = Pattern.compile(
            "电话|联系|邮箱|住址|姓名|证件|身份证|微信|@|\\d{7,}|https?://|没有|从未|未使用|不熟悉|不会|仅了解");
    private static final Pattern EXPERIENCE = Pattern.compile("求职|意向|经历|经验|项目|技能|负责|开发|优化|实现|搭建|设计|管理");
    private final ResumeReader resumes;
    private final JobCatalog catalog;
    private final JobSearchIndex index;
    private final JobVectors vectors;
    private final ApiSupport data;

    ResumeRecommendations(ResumeReader resumes, JobCatalog catalog, JobSearchIndex index, JobVectors vectors, ApiSupport data) {
        this.resumes = resumes;
        this.catalog = catalog;
        this.index = index;
        this.vectors = vectors;
        this.data = data;
    }

    private record Candidate(Map<String, Object> job, int mentions, double similarity) {
        long id() { return ((Number) job.get("id")).longValue(); }
        Map<String, Object> brief() {
            return Map.of("id", id(), "title", job.get("title"), "requirements", job.get("requirements"),
                    "skills", job.get("skills"));
        }
    }

    private record Report(ObjectNode view, int supported, double similarity) {}

    JsonNode find(JsonNode input, LongSupplier account, RestClient client) {
        long owner = account.getAsLong();
        if (!input.isObject() || !INPUT.containsAll(input.properties().stream().map(Map.Entry::getKey).toList())
                || input.has("generate") && !input.get("generate").isBoolean()) throw invalid();
        boolean generate = input.path("generate").asBoolean(false);
        var query = new JobQuery(null, filter(input, "city"), filter(input, "experience"), filter(input, "education"),
                filter(input, "district"), filter(input, "category"), filter(input, "channel"), null, null);
        Current resume = resumes.current(owner).value();
        if (resume.version() == 0) throw fail(HttpStatus.CONFLICT, "请先保存在线简历，再按简历找职位");
        var result = JsonNodeFactory.instance.objectNode().put("version", resume.version())
                .put("semantic", "unused").put("enabled", false);
        var items = result.putArray("items");
        var jobs = catalog.query(query).items();
        var selected = shortlist(resume.content(), query, jobs, result);
        if (!selected.isEmpty()) {
            // Only jobs still public and unchanged may enter the private review.
            checkLive(selected, resume, account);
            JsonNode response;
            try {
                response = client.post().uri("/recommend/review").body(Map.of(
                        "owner_id", owner, "version", resume.version(), "resume", resume.content(),
                        "jobs", selected.stream().map(Candidate::brief).toList(), "generate", generate))
                        .retrieve().body(JsonNode.class);
            } catch (RestClientException unavailable) {
                throw fail(HttpStatus.SERVICE_UNAVAILABLE, "简历推荐暂时不可用，仍可搜索职位和投递");
            }
            checkLive(selected, resume, account);
            require(response != null && response.path("enabled").isBoolean() && response.path("items").isArray()
                    && response.get("items").size() == selected.size());
            result.put("enabled", response.get("enabled").booleanValue());
            var reports = new ArrayList<Report>();
            for (int i = 0; i < selected.size(); i++) {
                var candidate = selected.get(i);
                var raw = response.get("items").get(i);
                require(raw.path("id").isIntegralNumber() && raw.get("id").canConvertToLong()
                        && raw.get("id").longValue() == candidate.id());
                ObjectNode view = (ObjectNode) MatchEvidence.verify(raw, candidate.job, resume);
                enrich(view, raw, generate && result.get("enabled").asBoolean());
                int supported = 0;
                boolean uncertain = false;
                for (var row : view.path("rows")) {
                    if ("有原文依据".equals(row.path("state").asText())) supported++;
                    if ("待核实".equals(row.path("state").asText())) uncertain = true;
                }
                // A semantic neighbour alone never establishes a skill, and a negation is not a positive hit.
                if (supported == 0 && (uncertain || candidate.similarity == 0)) continue;
                view.remove("text");
                view.put("id", candidate.id()).put("stamp", stamp(resume, candidate.job))
                        .put("semantic", candidate.similarity > 0);
                for (var key : List.of("company", "salary", "city", "district"))
                    view.put(key, candidate.job.get(key).toString());
                reports.add(new Report(view, supported, candidate.similarity));
            }
            reports.sort(Comparator.comparingInt(Report::supported).reversed()
                    .thenComparing(Comparator.comparingDouble(Report::similarity).reversed())
                    .thenComparingLong(r -> r.view.get("id").longValue()));
            reports.stream().limit(LIMIT).forEach(report -> items.add(report.view));
        } else {
            checkLive(selected, resume, account);
        }
        return result;
    }

    private List<Candidate> shortlist(String content, JobQuery query, List<Map<String, Object>> jobs, ObjectNode output) {
        if (jobs.isEmpty()) return List.of();
        String text = profile(content);
        Map<Long, JobVectors.Hit> hits = Map.of();
        if (!text.isBlank()) {
            try {
                boolean elastic = index.enabled();
                hits = elastic ? index.semantic(vectors.query(text), query) : vectors.local(text, jobs);
                output.put("semantic", elastic ? "elasticsearch" : "local");
            } catch (RuntimeException unavailable) {
                // Skill lookup remains available when the public vector service is missing or busy.
                output.put("semantic", "unavailable");
            }
        }
        var mentions = new HashMap<String, Boolean>();
        var ranked = new ArrayList<Candidate>();
        double best = 0;
        for (var job : jobs) {
            var labels = MatchEvidence.labels(job);
            if (labels.isEmpty()) continue;
            int count = 0;
            for (var label : labels) {
                if (mentions.computeIfAbsent(label, key -> MatchEvidence.skill(key).matcher(content).find())) count++;
            }
            var hit = hits.get(((Number) job.get("id")).longValue());
            double similarity = hit != null && hit.similarity() >= MIN_SIMILARITY
                    && JobVectors.key(JobVectors.text(job)).equals(hit.key()) ? hit.similarity() : 0;
            best = Math.max(best, similarity);
            if (count > 0 || similarity > 0) ranked.add(new Candidate(job, count, similarity));
        }
        double threshold = Math.max(MIN_SIMILARITY, best - MAX_GAP);
        return ranked.stream().filter(c -> c.mentions > 0 || c.similarity >= threshold)
                .map(c -> c.similarity >= threshold ? c : new Candidate(c.job, c.mentions, 0))
                .sorted(Comparator.comparingInt(Candidate::mentions).reversed()
                        .thenComparing(Comparator.comparingDouble(Candidate::similarity).reversed())
                        .thenComparingLong(Candidate::id))
                .limit(SHORTLIST).toList();
    }

    // Keep the embedding request short and private. The encoder's query route has no document cache.
    private static String profile(String content) {
        var parts = new ArrayList<String>();
        for (String fragment : content.split("[\\r\\n。；;]+")) {
            var part = fragment.strip();
            if (!part.isBlank() && !OMIT.matcher(part).find()) parts.add(part);
        }
        parts.sort(Comparator.comparing(s -> !EXPERIENCE.matcher(s).find()));
        String profile = String.join("。", parts);
        return profile.substring(0, profile.offsetByCodePoints(0, Math.min(160, profile.codePointCount(0, profile.length()))));
    }

    private static void enrich(ObjectNode view, JsonNode raw, boolean allowed) {
        require(raw.path("remote").isBoolean() && (!raw.get("remote").booleanValue() || allowed));
        view.put("remote", raw.get("remote").booleanValue());
        view.put("source", raw.get("remote").booleanValue() ? "本地核对 · DeepSeek 辅助提问" : "本地规则核对");
        var rows = view.get("rows");
        var guide = raw.path("guide");
        require(guide.isArray() && guide.size() <= 3);
        record Prompt(int line, String focus) {}
        var choices = new HashMap<Integer, Prompt>();
        for (var item : guide) {
            require(item.path("row").isInt() && item.path("line").isInt() && item.path("focus").isTextual());
            int pos = item.get("row").intValue(), line = item.get("line").intValue();
            String focus = item.get("focus").textValue();
            require(pos > 0 && pos <= rows.size() && Set.of("context", "action", "result").contains(focus)
                    && choices.put(pos, new Prompt(line, focus)) == null);
            var citations = rows.get(pos - 1).get("citations");
            boolean valid = citations.isEmpty() && line == 0;
            for (var source : citations) if (source.get("line").intValue() == line) valid = true;
            require(valid);
        }
        for (int i = 0; i < rows.size(); i++) {
            var row = (ObjectNode) rows.get(i);
            row.remove("quote");
            String label = row.get("label").asText();
            Prompt prompt = choices.getOrDefault(i + 1, new Prompt(0, "context"));
            String question = switch (prompt.focus()) {
                case "action" -> "使用 " + label + " 时，你具体负责了什么？";
                case "result" -> "怎样验证使用 " + label + " 后的效果？";
                default -> "你在哪个项目中使用过 " + label + "？";
            };
            String evidence = prompt.line() > 0 ? "简历第 " + prompt.line() + " 行" : "简历原文";
            switch (row.get("state").asText()) {
                case "有原文依据" -> row.put("explanation", evidence + "提到了该技能，熟练程度仍需结合项目判断。")
                        .put("question", question);
                case "待核实" -> row.put("explanation", "原文包含否定或不确定的描述，未计入已确认技能。")
                        .put("question", "你是否实际使用过 " + label + "？请核实对应经历。");
                default -> row.put("explanation", "未找到对应的技能描述，不能据此判断你是否具备这项能力。")
                        .put("question", "是否有与 " + label + " 有关的经历可以补充？");
            }
        }
    }

    Map<String, Object> verify(JsonNode input, long owner) {
        if (!input.isObject() || input.size() != 2 || !positive(input.path("version"))
                || !input.path("items").isArray() || input.get("items").isEmpty() || input.get("items").size() > LIMIT)
            throw invalid();
        var resume = resumes.inTransaction(owner);
        if (resume.version() != input.get("version").longValue()) throw stale();
        var ids = new HashSet<Long>();
        for (var item : input.get("items")) {
            if (!item.isObject() || item.size() != 2 || !positive(item.path("id")) || !item.path("stamp").isTextual()
                    || !ids.add(item.get("id").longValue())) throw invalid();
        }
        var live = live(List.copyOf(ids));
        for (var item : input.get("items")) {
            var row = live.get(item.get("id").longValue());
            if (row == null || !stamp(resume, row).equals(item.get("stamp").textValue())) throw stale();
        }
        return Map.of("valid", true, "content", resume.content());
    }

    private void checkLive(List<Candidate> selected, Current resume, LongSupplier account) {
        if (account.getAsLong() != resume.candidateId() || !resume.equals(resumes.inTransaction(resume.candidateId())))
            throw stale();
        if (selected.isEmpty()) return;
        var live = live(selected.stream().map(Candidate::id).toList());
        for (var candidate : selected) {
            var row = live.get(candidate.id());
            if (row == null || !stamp(resume, candidate.job).equals(stamp(resume, row))) throw stale();
        }
    }

    private Map<Long, Map<String, Object>> live(List<Long> ids) {
        var current = new HashMap<Long, Map<String, Object>>();
        for (var row : new JobQuery(null, null, null, null, null, null, null, null, ids).read(data.db))
            current.put(((Number) row.get("id")).longValue(), row);
        return current;
    }

    private static String stamp(Current resume, Map<String, Object> job) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            // Both the jobs service and direct JDBC use the same public projection.
            var parts = new ArrayList<Object>(List.of(resume.candidateId(), resume.version()));
            for (var field : List.of("id", "company_id", "company", "title", "skills", "requirements", "description",
                    "salary", "city", "district", "education", "experience", "category", "channel"))
                parts.add(job.get(field));
            // Jackson includes zero seconds while LocalDateTime.toString() may omit them.
            parts.add(java.time.LocalDateTime.parse(job.get("updated_at").toString()));
            for (var part : parts) {
                byte[] bytes = String.valueOf(part).getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean positive(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToLong() && n.longValue() > 0;
    }

    private static String filter(JsonNode input, String key) {
        if (!input.has(key)) return "";
        if (!input.get(key).isTextual()) throw invalid();
        return ApiSupport.optional(input.get(key).textValue(), 80, "职位筛选");
    }

    private static void require(boolean valid) {
        if (!valid) throw fail(HttpStatus.BAD_GATEWAY, "无法核实推荐依据，请重试或手动查找职位");
    }

    private static ResponseStatusException invalid() {
        return fail(HttpStatus.BAD_REQUEST, "请检查筛选条件或报告编号");
    }

    private static ResponseStatusException stale() {
        return fail(HttpStatus.CONFLICT, "简历或岗位已更新，请重新按简历找职位");
    }
}
