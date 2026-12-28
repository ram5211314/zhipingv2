package cn.zhiping;

import cn.zhiping.applications.core.ApplicationQueries;
import cn.zhiping.jobs.core.JobQuery;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static cn.zhiping.ApiSupport.fail;

/** Read-only tools. The planner never chooses an account, a row ID, a URL or a database operation. */
@Component
final class CandidateChat {
    private static final int LIMIT = 6;
    private static final Map<String, String> STAGES = Map.of("SUBMITTED", "已投递", "VIEWED", "已查看",
            "INTERVIEW", "面试中", "OFFER", "已录用", "REJECTED", "不合适");
    private static final Map<String, String> HEADINGS = Map.of("jobs", "公开在招职位",
            "applications", "你的投递进度", "feedback", "招聘方公开留言");
    private static final Map<String, Set<String>> FRAMES = Map.of(
            "applications", Set.of("{record} 当前为{fact}，更新于{time}。", "{time} 更新了{record}的进度，{fact}。"),
            "feedback", Set.of("{record} 的公开记录写明「{fact}」，更新于{time}。"),
            "jobs", Set.of("{record} 的招聘信息为{fact}，更新于{time}。", "{record}（{fact}）于{time}更新。"));
    private static final java.util.regex.Pattern SLOT = java.util.regex.Pattern.compile("\\{(record|fact|time)}");
    private static final String LOCAL = "本地查询 · 本人可见记录 · 只读";
    private final ApiSupport data;
    private final ApplicationService applications;
    private final ApplicationQueries live;
    private final JobCatalog catalog;

    CandidateChat(ApiSupport data, ApplicationService applications, JobCatalog catalog) {
        this.data = data;
        this.applications = applications;
        this.live = new ApplicationQueries(data.db);
        this.catalog = catalog;
    }

    record Question(String question, Ref context) {}
    record Verification(List<Ref> citations) {}
    record Ref(String kind, long id, String version) {}
    record Fact(String title, String company, String quote, String updatedAt) {}
    record Citation(String kind, long id, String version, String title, String company, String quote, String updatedAt) {
        Ref ref() { return new Ref(kind, id, version); }
        Fact fact() { return new Fact(title, company, quote, updatedAt); }
    }
    record Answer(String text, String source, boolean progress, List<Citation> citations) {}
    private record Plan(String tool, String query, String status, boolean remote) {}
    private record Outline(String frame, List<Citation> rows) {}

    Answer answer(Question input, LongSupplier account, RestClient client) {
        long owner = account.getAsLong();
        String question = ApiSupport.required(input.question(), 1500, "问题");
        Ref context = input.context();
        if (context != null) verify(owner, List.of(context));
        var plan = plan(call(client, "/chat/plan", Map.of("question", question,
                "context", context == null ? "" : context.kind())));
        if (plan.tool().equals("refuse")) {
            return message("我只能查询本人投递和公开职位，不能查看他人信息、推断企业内部评价或代你操作。");
        }
        if (plan.tool().equals("unsupported")) {
            return message("没有可靠依据回答这个问题。可以查自己的投递进度、公开记录或在招职位。");
        }
        boolean jobs = plan.tool().equals("jobs");
        if (context != null && !context.kind().equals(jobs ? "job" : "application")) {
            return message("这个问题超出了所选记录的范围，请先取消追问再查询。");
        }
        if (account.getAsLong() != owner) throw stale();
        List<Citation> citations = jobs ? jobs(owner, plan, context) : progress(owner, plan, context);
        if (citations.isEmpty()) {
            if (context != null) verify(owner, List.of(context));
            return message(jobs ? "没有查到符合条件的公开在招职位，请换个关键词。"
                    : "没有查到符合条件的本人投递记录，无法推断招聘进度。");
        }
        if (context != null && !context.equals(citations.getFirst().ref())) throw stale();
        var result = call(client, "/chat/compose", Map.of("question", question, "tool", plan.tool(),
                "facts", citations.stream().map(Citation::fact).toList(), "remote", plan.remote()));
        var outline = order(result, plan, citations);
        var ordered = outline.rows();
        // A remote call may outlive the session, a review decision or an interview change.
        if (account.getAsLong() != owner) throw stale();
        verify(owner, ordered.stream().map(Citation::ref).toList());
        String heading = plan.tool().equals("feedback") ? "投递记录中的公开信息，不能据此推断录用原因" : HEADINGS.get(plan.tool());
        var text = new StringBuilder(heading);
        if (ordered.size() == LIMIT) text.append("（最多展示 6 条）");
        int i = 0;
        for (Citation row : ordered) {
            var values = Map.of("record", row.title() + " · " + row.company(), "fact", row.quote(),
                    "time", row.updatedAt().substring(0, 16).replace('T', ' '));
            // Single-pass substitution keeps braces and dollar signs in user data literal.
            String line = SLOT.matcher(outline.frame()).replaceAll(
                    match -> java.util.regex.Matcher.quoteReplacement(values.get(match.group(1))));
            text.append("\n[").append(++i).append("] ").append(line);
        }
        String source = result.path("remote").asBoolean() ? "DeepSeek 编排 · 本地核验 · 只读" : LOCAL;
        return new Answer(text.toString(), source, !jobs, ordered);
    }

    private static Answer message(String text) {
        return new Answer(text, LOCAL, false, List.of());
    }

    private static JsonNode call(RestClient client, String path, Object input) {
        try {
            JsonNode result = client.post().uri(path).body(input).retrieve().body(JsonNode.class);
            if (result == null || !result.isObject()) throw invalid();
            return result;
        } catch (RestClientException ex) {
            throw fail(HttpStatus.SERVICE_UNAVAILABLE, "求职助手暂时不可用，仍可到投递记录或职位页直接查看。");
        }
    }

    private static Plan plan(JsonNode node) {
        if (node.size() != 4 || !node.path("tool").isTextual() || !node.path("query").isTextual()
                || !node.path("status").isTextual() || !node.path("remote").isBoolean()) throw invalid();
        var plan = new Plan(node.get("tool").textValue(), node.get("query").textValue().strip(),
                node.get("status").textValue(), node.get("remote").booleanValue());
        if (!HEADINGS.containsKey(plan.tool()) && !Set.of("refuse", "unsupported").contains(plan.tool())) throw invalid();
        if (!plan.status().isEmpty() && (!STAGES.containsKey(plan.status()) || plan.tool().equals("jobs"))) throw invalid();
        if (plan.query().length() > 160 || (!plan.query().isEmpty() && JobSearchTerms.tokens(plan.query()).isEmpty())) {
            throw invalid();
        }
        return plan;
    }

    private static Outline order(JsonNode result, Plan plan, List<Citation> rows) {
        // Only an exact permutation of the server's numbered evidence is a valid answer.
        if (result.size() != 2 || !result.path("template").isTextual() || !result.path("remote").isBoolean()
                || (result.get("remote").booleanValue() && !plan.remote())) throw invalid();
        String template = result.get("template").textValue();
        if (template.length() > 128) throw invalid();
        var lines = template.lines().toList();
        boolean generated = result.get("remote").booleanValue();
        int offset = generated ? 2 : 1;
        if (lines.size() != rows.size() + offset) throw invalid();
        if (!lines.getFirst().equals(HEADINGS.get(plan.tool()))) throw invalid();
        String frame = generated ? lines.get(1) : "{record} · {fact} · 更新于 {time}";
        if (generated && !FRAMES.get(plan.tool()).contains(frame)) throw invalid();
        var ordered = new ArrayList<Citation>();
        for (var line : lines.subList(offset, lines.size())) {
            if (!line.matches("\\{[0-5]\\}")) throw invalid();
            int index = line.charAt(1) - '0';
            if (index >= rows.size() || ordered.contains(rows.get(index))) throw invalid();
            ordered.add(rows.get(index));
        }
        return new Outline(frame, ordered);
    }

    private List<Citation> jobs(long owner, Plan plan, Ref context) {
        var words = List.of(plan.query().split("\\s+"));
        var groups = JobSearchTerms.groups(plan.query());
        var rows = catalog.query(new JobQuery(null, "", "", "", "", "", "", null,
                context == null ? null : List.of(context.id()))).items();
        var cities = rows.stream().map(row -> row.get("city")).filter(words::contains).distinct().toList();
        return rows.stream()
                .filter(row -> cities.isEmpty() || cities.contains(row.get("city")))
                .filter(row -> JobSearchTerms.score(row, groups) >= 0)
                .sorted(Comparator.comparingLong(CandidateChat::id).reversed())
                .limit(LIMIT).map(row -> job(owner, row)).toList();
    }

    private List<Citation> progress(long owner, Plan plan, Ref context) {
        var groups = JobSearchTerms.groups(plan.query());
        return applications.candidates(owner).value().stream()
                .filter(row -> context == null || context.id() == id(row))
                .filter(row -> plan.status().isEmpty() || plan.status().equals(row.get("status")))
                .filter(row -> JobSearchTerms.score(row, groups) >= 0)
                .map(row -> application(owner, row))
                .sorted(Comparator.comparing(Citation::updatedAt).reversed()
                        .thenComparing(Comparator.comparingLong(Citation::id).reversed()))
                .limit(LIMIT).toList();
    }

    void verify(long owner, List<Ref> refs) {
        if (refs == null || refs.isEmpty() || refs.size() > LIMIT) {
            throw fail(HttpStatus.BAD_REQUEST, "需要核对 1 至 6 条引用");
        }
        var ids = new HashSet<Long>();
        var jobIds = new ArrayList<Long>();
        for (var ref : refs) {
            if (ref == null || ref.id() <= 0 || ref.version() == null || !ref.version().matches("[0-9a-f]{64}")) throw stale();
            if ("application".equals(ref.kind())) ids.add(ref.id());
            else if ("job".equals(ref.kind())) jobIds.add(ref.id());
            else throw stale();
        }
        var current = new HashSet<Ref>();
        if (!ids.isEmpty()) {
            live.candidates(owner).stream().filter(row -> ids.contains(row.id()))
                    .forEach(row -> current.add(application(owner, row.view()).ref()));
        }
        if (!jobIds.isEmpty()) {
            JobQuery.detail(jobIds.getFirst()).withIds(jobIds).read(data.db)
                    .forEach(row -> current.add(job(owner, row).ref()));
        }
        if (current.size() != refs.size() || !current.containsAll(refs)) throw stale();
    }

    private Citation job(long owner, Map<String, Object> row) {
        String quote = row.get("city") + " · " + row.get("salary") + " · " + row.get("skills");
        var version = List.of(row.get("description"), row.get("requirements"), row.get("company_id").toString(),
                row.get("experience"), row.get("education"), row.get("district"), row.get("address"),
                row.get("category"), row.get("channel"));
        return citation(owner, "job", row, quote, time(row.get("updated_at")), version);
    }

    @SuppressWarnings("unchecked")
    private Citation application(long owner, Map<String, Object> row) {
        var history = (List<Map<String, Object>>) row.get("history");
        var updated = time(row.get("updated_at"));
        String quote = STAGES.get(row.get("status"));
        if (!history.isEmpty()) {
            var event = history.getLast();
            var changedAt = time(event.get("changed_at"));
            if (changedAt.isAfter(updated)) updated = changedAt;
            String note = event.get("note").toString().strip();
            if (!note.isEmpty()) quote += " · " + note;
        }
        return citation(owner, "application", row, quote, updated, List.of(row.get("job_id"), history.size()));
    }

    private static long id(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    private static LocalDateTime time(Object value) {
        return value instanceof LocalDateTime date ? date : LocalDateTime.parse(value.toString());
    }

    private Citation citation(long owner, String kind, Map<String, Object> row, String quote,
                              LocalDateTime updated, List<?> revision) {
        var title = row.get("title").toString();
        var company = row.get("company").toString();
        // The version is a freshness check only. Every read independently checks ownership and visibility.
        String version;
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var fields = new ArrayList<Object>(List.of(owner, kind, id(row), title, company, quote, updated.toString()));
            fields.addAll(revision);
            for (Object part : fields) {
                byte[] bytes = part.toString().getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            version = HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        return new Citation(kind, id(row), version, title, company, quote, updated.toString());
    }

    private static ResponseStatusException stale() {
        return fail(HttpStatus.CONFLICT, "引用记录已更新或不可用，请重新查询。");
    }

    private static ResponseStatusException invalid() {
        return fail(HttpStatus.BAD_GATEWAY, "无法核实回答依据，请稍后重新查询。");
    }
}
