package cn.zhiping.fairs.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

public final class FairStore {
    public record Actor(long id, long version, boolean manage) {}
    public record Registration(Actor actor, long fairId) {}
    public record Save(Actor actor, UUID operationId, Long id, String title, String place, LocalDateTime time,
                       String status, List<Long> companies) {}
    public record Result(long id) {}
    static final List<String> STATES = List.of("DRAFT", "OPEN", "LIVE", "CLOSED");
    private final JdbcTemplate db;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;
    private final String share;
    private final ObjectMapper mapper;

    public FairStore(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper mapper, boolean mysql) {
        this.db = db;
        this.mapper = mapper;
        this.share = mysql ? " for share" : " for update";
        reads = new TransactionTemplate(manager);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        writes = new TransactionTemplate(manager);
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private void verify(Actor actor, boolean manage, boolean lock) {
        if (actor == null || actor.manage() != manage) throw denied();
        var rows = db.queryForList("""
                select permissions from accounts where id=? and session_version=? and role=? and status='ACTIVE'
                """ + (lock ? share : ""), actor.id(), actor.version(), manage ? "ADMIN" : "CANDIDATE");
        if (rows.size() != 1) throw denied();
        Object permissions = rows.getFirst().get("permissions");
        if (manage && permissions != null) {
            try {
                var list = mapper.readTree(permissions.toString());
                if (!list.isArray() || !hasFairPermission(list)) throw denied();
            } catch (JsonProcessingException e) {
                throw denied();
            }
        }
    }

    private boolean hasFairPermission(com.fasterxml.jackson.databind.JsonNode list) {
        for (var permission : list) if ("fairs".equals(permission.textValue())) return true;
        return false;
    }

    public List<FairQueries.Fair> list(Actor actor) {
        return reads.execute(tx -> {
            if (actor != null) verify(actor, actor.manage(), false);
            return FairQueries.list(db, actor);
        });
    }

    public Result join(Registration registration) {
        return writes.execute(tx -> {
            var actor = registration.actor();
            verify(actor, false, true);
            long fair = registration.fairId();
            if (fair <= 0) throw invalid();
            var row = one("select status from fairs where id=? for update", fair);
            if (!"OPEN".equals(row.get("status"))) throw conflict("该招聘会未开放报名");
            // Closing the fair takes the same lock. A replay preserves the original registration time.
            if (db.queryForList("select candidate_id from fair_members where fair_id=? and candidate_id=?",
                    fair, actor.id()).isEmpty()) {
                db.update("insert into fair_members (fair_id,candidate_id) values (?,?)", fair, actor.id());
            }
            return new Result(fair);
        });
    }

    public Result save(Save request) {
        return writes.execute(tx -> {
            verify(request.actor(), true, true);
            if (request.operationId() == null) throw invalid();
            String key = request.operationId().toString();
            long actor = request.actor().id();
            // One gateway request keeps its ID across the remote attempt and local recovery.
            try {
                db.update("insert into fair_operations (operation_id,actor_id) values (?,?)", key, actor);
            } catch (DuplicateKeyException duplicate) {
                var rows = db.queryForList("select fair_id from fair_operations where operation_id=? and actor_id=?",
                        Long.class, key, actor);
                if (rows.size() != 1 || rows.getFirst() == null) throw conflict("请刷新招聘会列表");
                return new Result(rows.getFirst());
            }
            long id = edit(request);
            db.update("insert into audit_logs (account_id,action,target) values (?,?,?)",
                    actor, "保存招聘会：" + one("select status from fairs where id=?", id).get("status"), Long.toString(id));
            db.update("update fair_operations set fair_id=? where operation_id=?", id, key);
            return new Result(id);
        });
    }

    private long edit(Save request) {
        Long id = request.id();
        Map<String, Object> current = id == null ? Map.of() : one(
                "select title,place,event_time,status from fairs where id=? for update", id);
        String title = field(request.title(), current, "title", 120);
        String place = field(request.place(), current, "place", 240);
        String status = field(request.status(), current, "status", 20);
        var time = request.time();
        if (time == null && current.get("event_time") instanceof LocalDateTime existing) time = existing;
        if (time == null && current.get("event_time") instanceof java.sql.Timestamp t) time = t.toLocalDateTime();
        if (time == null || !STATES.contains(status)) throw invalid();
        if (id == null) {
            var keys = new GeneratedKeyHolder();
            var eventTime = time;
            db.update(connection -> {
                var ps = connection.prepareStatement("insert into fairs (title,place,event_time,status) values (?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, title);
                ps.setString(2, place);
                ps.setObject(3, eventTime);
                ps.setString(4, status);
                return ps;
            }, keys);
            id = keys.getKey().longValue();
        } else {
            String previous = (String) current.get("status");
            if (STATES.indexOf(status) < STATES.indexOf(previous)
                    || ("DRAFT".equals(previous) && "LIVE".equals(status))) {
                throw conflict("当前招聘会状态不能回退或跳过发布");
            }
            db.update("update fairs set title=?,place=?,event_time=?,status=? where id=?", title, place, time, status, id);
        }
        if (request.companies() != null) {
            if (request.companies().size() > 100) throw invalid();
            db.update("delete from fair_companies where fair_id=?", id);
            for (Long company : new LinkedHashSet<>(request.companies())) {
                if (company == null || company <= 0) throw invalid();
                one("select id from companies where id=?" + share, company);
                db.update("insert into fair_companies (fair_id,company_id) values (?,?)", id, company);
            }
        }
        return id;
    }

    private Map<String, Object> one(String sql, long id) {
        var rows = db.queryForList(sql, id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该记录");
        return rows.getFirst();
    }

    private String field(String value, Map<String, Object> old, String name, int limit) {
        if (value == null) value = (String) old.get(name);
        if (value == null || value.isBlank() || value.length() > limit || value.indexOf(0) >= 0) throw invalid();
        return value.strip();
    }

    private ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "招聘会信息不完整或格式无效");
    }

    private ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号没有此项招聘会权限");
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
