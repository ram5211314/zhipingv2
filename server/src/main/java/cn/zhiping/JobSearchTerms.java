package cn.zhiping;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

final class JobSearchTerms {
    private static final Pattern TOKENS = Pattern.compile("\\p{IsHan}+|[a-z0-9]+(?:\\.[a-z0-9]+)*(?:\\+\\+|#)?");
    private static final List<List<String>> SYNONYMS = List.of(
            List.of("前端", "前端开发", "frontend", "front-end"),
            List.of("后端", "后端开发", "服务端", "backend", "back-end"),
            List.of("javascript", "js"), List.of("typescript", "ts"),
            List.of("数据库", "database"), List.of("实习", "实习生", "intern", "internship"),
            List.of("全栈", "fullstack", "full-stack"));
    static final List<Field> FIELDS = List.of(new Field("title", 32), new Field("company", 8),
            new Field("skills", 4), new Field("city", 4), new Field("district", 2),
            new Field("description", 2), new Field("requirements", 1));

    private JobSearchTerms() {}

    static List<List<String>> groups(String query) {
        return tokens(query).stream().distinct().map(token -> SYNONYMS.stream()
                .filter(group -> group.contains(token)).findFirst().orElseGet(() -> List.of(token)))
                .distinct().toList();
    }

    static List<String> tokens(String value) {
        var normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("\\b(front|back|full)[ -]+(end|stack)\\b", "$1$2");
        var matcher = TOKENS.matcher(normalized);
        var tokens = new ArrayList<String>();
        while (matcher.find()) {
            tokens.add(matcher.group());
        }
        return tokens;
    }

    static Map<String, List<String>> document(Map<String, Object> job) {
        var fields = new java.util.HashMap<String, List<String>>();
        for (var field : FIELDS) {
            fields.put(field.name(), tokens(Objects.toString(job.get(field.name()), "")));
        }
        return fields;
    }

    static int score(Map<String, Object> job, List<List<String>> groups) {
        if (groups.isEmpty()) {
            return 0;
        }
        var fields = document(job);
        int score = 0;
        for (var group : groups) {
            int match = 0;
            for (var field : FIELDS) {
                if (fields.get(field.name()).stream().anyMatch(word -> group.stream().anyMatch(term -> matches(word, term)))) {
                    match += field.weight();
                }
            }
            if (match == 0) {
                return -1;
            }
            score += match;
        }
        return score;
    }

    private static boolean matches(String word, String term) {
        return han(term) ? word.contains(term) : word.equals(term);
    }

    static boolean han(String term) {
        return Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN;
    }

    record Field(String name, int weight) {}
}
