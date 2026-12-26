package cn.zhiping;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class ApiSupport {
    static final Set<String> ADMIN_PERMISSIONS = Set.of(
            "users", "companies", "jobs", "fairs", "reports", "organization", "system");

    final JdbcTemplate db;
    private final ObjectMapper mapper;

    private final boolean queueNotices;

    ApiSupport(JdbcTemplate db, ObjectMapper mapper, Environment environment) {
        this.db = db;
        this.mapper = mapper;
        queueNotices = environment.matchesProfiles("kafka");
    }

    List<Map<String, Object>> rows(String sql, Object... args) {
        var records = db.queryForList(sql, args);
        for (var row : records) {
            row.replaceAll((key, value) -> value instanceof Timestamp time ? time.toLocalDateTime() : value);
        }
        return records;
    }

    Map<String, Object> one(String sql, Object... args) {
        var rows = rows(sql, args);
        if (rows.isEmpty()) {
            throw fail(HttpStatus.NOT_FOUND, "找不到该记录");
        }
        return rows.getFirst();
    }

    Map<String, Object> payload(String data) {
        if (data == null || data.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return mapper.readValue(data, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取已存储的 JSON", e);
        }
    }

    String json(Object data) {
        try {
            String value = mapper.writeValueAsString(data);
            if (value.length() > 12000) {
                throw fail(HttpStatus.BAD_REQUEST, "保存内容不能超过 12000 个字符");
            }
            return value;
        } catch (JsonProcessingException e) {
            throw fail(HttpStatus.BAD_REQUEST, "无法保存该内容");
        }
    }

    List<String> permissions(String data) {
        if (data == null) {
            return ADMIN_PERMISSIONS.stream().sorted().toList();
        }
        try {
            return mapper.readValue(data, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取已存储的权限", e);
        }
    }

    void audit(long actor, String action, Object target) {
        db.update("insert into audit_logs (account_id, action, target) values (?,?,?)", actor, action, target.toString());
    }

    void notice(long recipient, String content) {
        db.update(queueNotices ? "insert into notice_tasks (account_id, content) values (?,?)"
                : "insert into notices (account_id, content) values (?,?)", recipient, content);
    }

    void notifyCompany(long companyId, String content) {
        db.update("""
                insert into %s (account_id,content)
                select id, ? from accounts where company_id = ? and role = 'RECRUITER' and status = 'ACTIVE'
                """.formatted(queueNotices ? "notice_tasks" : "notices"), content, companyId);
    }

    long insert(String sql, Object... args) {
        var keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, keys);
        return java.util.Objects.requireNonNull(keys.getKey()).longValue();
    }

    static String required(Object value, int limit, String label) {
        String text = optional(value, limit, label);
        if (text.isBlank()) {
            throw fail(HttpStatus.BAD_REQUEST, label + "不能为空");
        }
        return text;
    }

    static String optional(Object value, int limit, String label) {
        if (value == null) {
            return "";
        }
        if (!(value instanceof String text) || text.length() > limit || text.indexOf('\u0000') >= 0) {
            throw fail(HttpStatus.BAD_REQUEST, label + "格式无效或超过 " + limit + " 个字符");
        }
        return text.strip();
    }

    static String options(Object input, Set<String> allowed, String label) {
        String chosen = required(input, 40, label);
        if (!allowed.contains(chosen)) {
            throw fail(HttpStatus.BAD_REQUEST, label + "无效");
        }
        return chosen;
    }

    static long id(Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof String) {
            try {
                long id = Long.parseLong(value.toString());
                if (id > 0) {
                    return id;
                }
            } catch (NumberFormatException ignored) {
                // Return a common client error for malformed or out-of-range identifiers.
            }
        }
        throw fail(HttpStatus.BAD_REQUEST, "编号无效");
    }

    static LocalDate date(String input) {
        try {
            return LocalDate.parse(input);
        } catch (DateTimeParseException e) {
            throw fail(HttpStatus.BAD_REQUEST, "日期格式无效");
        }
    }

    static LocalDateTime time(Object input) {
        String value = required(input, 35, "时间");
        try {
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw fail(HttpStatus.BAD_REQUEST, "请输入有效的日期和时间");
        }
    }

    static Map<String, Object> ok() {
        return Map.of("ok", true);
    }

    static Map<String, Object> ok(long id) {
        return Map.of("ok", true, "id", id);
    }

    static ResponseStatusException fail(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
