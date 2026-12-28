package cn.zhiping;

import cn.zhiping.resumes.core.ResumeQueries.Current;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;

/** Bind the analyzer's line references to the authenticated candidate and the exact saved resume. */
final class MatchEvidence {
    private static final String FOUND = "有原文依据";
    private static final String CHECK = "待核实";
    private static final String MISSING = "未提及";
    private static final Set<String> STATES = Set.of(FOUND, CHECK, MISSING);
    private static final Map<String, List<String>> ALIASES = loadAliases();
    private static final Pattern EDGE_SPACES = Pattern.compile("^[\\s\\x1c-\\x1f]+|[\\s\\x1c-\\x1f]+$",
            Pattern.UNICODE_CHARACTER_CLASS);

    private MatchEvidence() {}

    static JsonNode verify(JsonNode result, Map<String, Object> job, Current resume) {
        require(result != null && result.isObject() && number(result.path("owner_id")) == resume.candidateId()
                && number(result.path("version")) == resume.version());
        var labels = labels(job);
        var input = result.path("rows");
        require(input.isArray() && input.size() == labels.size());

        // Only send fields built from the trusted job, local resume and checked enums back to the browser.
        var response = JsonNodeFactory.instance.objectNode();
        response.put("title", job.get("title").toString());
        response.put("requirements", job.get("requirements").toString());
        response.put("source", "本地规则分析");
        response.put("text", "仅核对已保存简历中的技能描述，未提及不代表不会。");
        response.put("version", resume.version());
        var rows = response.putArray("rows");
        String[] lines = resume.content().split("\n", -1);
        var states = new HashMap<String, String>();
        for (int i = 0; i < labels.size(); i++) {
            String label = labels.get(i);
            JsonNode row = input.get(i);
            String state = row.path("state").asText("");
            require(label.equals(row.path("label").textValue()) && STATES.contains(state));
            states.put(label, state);
            JsonNode ids = row.path("citations");
            require(ids.isArray() && ids.size() <= 3 && ids.isEmpty() == MISSING.equals(state));
            var output = rows.addObject().put("label", label).put("state", state);
            var citations = output.putArray("citations");
            var seen = new HashSet<Integer>();
            var pattern = skill(label);
            for (var id : ids) {
                long n = number(id);
                require(n > 0 && n <= lines.length && seen.add((int) n));
                String line = lines[(int) n - 1].strip();
                var match = pattern.matcher(line);
                require(match.find());
                // Bound long lines while keeping the actual match and the surrounding language in view.
                int start = Math.max(0, match.start() - 120);
                int end = Math.min(line.length(), match.end() + 180);
                if (start > 0 && Character.isLowSurrogate(line.charAt(start))) start--;
                if (end < line.length() && Character.isLowSurrogate(line.charAt(end))) end++;
                String quote = line.substring(start, end);
                citations.addObject().put("line", n).put("quote", quote);
            }
            output.put("quote", citations.isEmpty() ? "" : citations.get(0).path("quote").textValue());
        }

        var groups = result.path("groups");
        require(groups.isArray() && groups.size() <= 100);
        var checked = response.putArray("groups");
        record GroupKey(String operator, Set<String> labels) {}
        var seen = new HashSet<GroupKey>();
        for (var group : groups) {
            String operator = group.path("operator").asText("");
            require("ANY".equals(operator) || "ALL".equals(operator));
            var terms = group.path("labels");
            require(terms.isArray() && terms.size() >= 2 && terms.size() <= labels.size());
            var members = new java.util.ArrayList<String>();
            int hits = 0;
            boolean absent = true;
            for (var term : terms) {
                String label = term.textValue();
                require(states.containsKey(label) && !members.contains(label)
                        && skill(label).matcher(job.get("requirements").toString()).find());
                members.add(label);
                if (FOUND.equals(states.get(label))) hits++;
                if (!MISSING.equals(states.get(label))) absent = false;
            }
            require(seen.add(new GroupKey(operator, Set.copyOf(members))));
            boolean satisfied = "ANY".equals(operator) ? hits > 0 : hits == members.size();
            var item = checked.addObject().put("operator", operator)
                    .put("state", satisfied ? FOUND : absent ? MISSING : CHECK);
            var names = item.putArray("labels");
            members.forEach(names::add);
        }
        return response;
    }

    static List<String> labels(Map<String, Object> job) {
        return Arrays.stream(job.get("skills").toString().split("[,，、/]"))
                .map(s -> EDGE_SPACES.matcher(s).replaceAll("")).filter(s -> !s.isEmpty()).distinct().toList();
    }

    static Pattern skill(String label) {
        var forms = ALIASES.getOrDefault(label.toLowerCase(Locale.ROOT), List.of(label));
        String choices = forms.stream().map(Pattern::quote).collect(Collectors.joining("|"));
        return Pattern.compile("(?<![a-z0-9_+#])(?<![a-z0-9_][.])(?:" + choices + ")(?![a-z0-9_+#]|[.][a-z])",
                Pattern.CASE_INSENSITIVE);
    }

    private static Map<String, List<String>> loadAliases() {
        try (var file = MatchEvidence.class.getResourceAsStream("/skill-aliases.json")) {
            var lookup = new HashMap<String, List<String>>();
            for (var group : new ObjectMapper().readValue(file, String[][].class)) {
                var forms = List.of(group);
                for (var name : forms) lookup.put(name.toLowerCase(Locale.ROOT), forms);
            }
            return Map.copyOf(lookup);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取技能别名表", e);
        }
    }

    private static long number(JsonNode value) {
        require(value.isIntegralNumber() && value.canConvertToLong());
        return value.longValue();
    }

    private static void require(boolean valid) {
        if (!valid) throw ApiSupport.fail(HttpStatus.BAD_GATEWAY, "无法核对匹配依据，请稍后重试。仍可手动投递。");
    }
}
