package cn.zhiping;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static cn.zhiping.ApiSupport.fail;

/** One private session per application. The browser never supplies a plan, a turn or a resume. */
@Component
final class InterviewPractice {
    private final ApiSupport data;
    private final ObjectMapper mapper;

    InterviewPractice(ApiSupport data, ObjectMapper mapper) {
        this.data = data;
        this.mapper = mapper;
    }

    private record Command(long application, String session, int revision, String answer, boolean restart) {
        static Command read(Map<String, Object> input) {
            long id = ApiSupport.id(input.get("application_id"));
            if (input.size() == 1) return new Command(id, null, 0, "", false);
            boolean restart = Boolean.TRUE.equals(input.get("restart"));
            if (!input.keySet().equals(Set.of("application_id", "session_id", "revision", restart ? "restart" : "answer"))
                    || !(input.get("revision") instanceof Integer rev) || rev < 0 || rev > 6) {
                throw fail(HttpStatus.BAD_REQUEST, "请使用当前练习的问题作答");
            }
            return new Command(id, ApiSupport.required(input.get("session_id"), 36, "练习编号"), rev,
                    restart ? "" : ApiSupport.required(input.get("answer"), 1500, "回答"), restart);
        }

        boolean replay(Session saved) {
            return !restart && saved != null && saved.id.equals(session) && saved.revision == revision + 1
                    && answer.equals(saved.state.path("history").path(revision).path("answer").textValue());
        }
    }

    private record Session(String id, int revision, JsonNode job, ObjectNode state) {
        ObjectNode result(Map<String, Object> application) {
            ObjectNode view = state.deepCopy();
            view.put("session_id", id).put("revision", revision)
                    .put("attachment", application.get("resume_file_id") != null);
            view.putPOJO("resume_version", application.get("resume_version"));
            return view;
        }
    }

    JsonNode step(Map<String, Object> input, LongSupplier account, RestClient client) {
        long owner = account.getAsLong();
        Command cmd = Command.read(input);
        var app = data.one("""
                select j.title,j.requirements,j.skills,a.resume_snapshot,a.resume_version,a.resume_file_id,
                       case when %s then 1 else 0 end as visible
                from applications a join jobs j on j.id=a.job_id join companies c on c.id=j.company_id
                where a.id=? and a.candidate_id=?
                """.formatted(RecruitmentApi.PUBLIC_JOB), cmd.application, owner);
        Session old = load(cmd.application);
        if (cmd.session == null) {
            if (old != null) return old.result(app);
        } else {
            if (cmd.replay(old)) return old.result(app);
            if (old == null || !old.id.equals(cmd.session) || old.revision != cmd.revision
                    || old.state.path("complete").asBoolean() != cmd.restart) throw conflict();
        }

        boolean start = old == null || cmd.restart;
        // A non-public listing may already contain new, unreviewed requirements.
        boolean visible = ((Number) app.get("visible")).intValue() == 1;
        JsonNode job = start ? mapper.valueToTree(Map.of("title", app.get("title"),
                "skills", visible ? app.get("skills") : "",
                "requirements", visible ? app.get("requirements") : "")) : old.job;
        String resume = app.get("resume_file_id") == null ? (String) app.get("resume_snapshot") : "";
        ObjectNode previous = start ? null : old.state;
        ObjectNode next = advance(client, job, resume, previous, cmd.answer);
        // The workflow runs outside any DB transaction. A competing request may already have won.
        if (account.getAsLong() != owner) throw conflict();
        Session updated = new Session(start ? UUID.randomUUID().toString() : old.id,
                start ? 0 : old.revision + 1, job, next);
        if (old == null) {
            try {
                data.db.update("""
                        insert into interview_practice(application_id,session_id,revision,job_snapshot,state_json)
                        values (?,?,?,?,?)
                        """, cmd.application, updated.id, updated.revision, job.toString(), next.toString());
            } catch (DuplicateKeyException concurrentStart) {
                return load(cmd.application).result(app);
            }
        } else if (data.db.update("""
                update interview_practice set session_id=?, revision=?, job_snapshot=?, state_json=?
                where application_id=? and session_id=? and revision=?
                """, updated.id, updated.revision, job.toString(), next.toString(),
                cmd.application, old.id, old.revision) == 0) {
            var winner = load(cmd.application);
            if (cmd.replay(winner)) return winner.result(app);
            throw conflict();
        }
        return updated.result(app);
    }

    private Session load(long application) {
        return data.db.query("""
                select session_id,revision,job_snapshot,state_json from interview_practice where application_id=?
                """, rs -> {
            if (!rs.next()) return null;
            try {
                return new Session(rs.getString(1), rs.getInt(2), mapper.readTree(rs.getString(3)),
                        mapper.readValue(rs.getString(4), ObjectNode.class));
            } catch (JsonProcessingException invalid) {
                throw fail(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取练习进度");
            }
        }, application);
    }

    private ObjectNode advance(RestClient client, JsonNode job, String resume, ObjectNode before, String answer) {
        ObjectNode request = mapper.createObjectNode().put("resume", resume).put("answer", answer);
        request.set("job", job);
        request.set("state", before);
        ObjectNode next;
        try {
            next = client.post().uri("/interview/step").body(request).retrieve().body(ObjectNode.class);
        } catch (RestClientException unavailable) {
            throw fail(HttpStatus.SERVICE_UNAVAILABLE, "模拟面试暂时不可用，已保存的进度不受影响，请稍后重试");
        }
        if (!validStep(next, before, answer, job.path("title").asText().strip())) {
            throw fail(HttpStatus.BAD_GATEWAY, "练习结果不完整，本次未保存，请重试");
        }
        return next;
    }

    // Never replace a good checkpoint with a truncated reply or a different answer history.
    private static boolean validStep(ObjectNode after, ObjectNode before, String answer, String title) {
        if (after == null || after.size() != 8 || !title.equals(after.path("title").textValue())
                || !after.path("plan").isArray() || after.path("plan").size() != 3
                || !after.path("index").isInt() || !after.path("followup").isBoolean()
                || !after.path("complete").isBoolean() || !after.path("next").isTextual()
                || !after.path("history").isArray() || !after.has("report") || after.toString().length() > 120000)
            return false;
        boolean done = after.get("complete").asBoolean();
        boolean follow = after.get("followup").asBoolean();
        int index = after.get("index").intValue();
        var history = after.get("history");
        if (done != after.get("next").asText().isBlank() || index < 1 || index > 3
                || (done ? !after.get("report").isObject() || follow || index != 3 : !after.get("report").isNull()))
            return false;
        if (before == null) return index == 1 && !follow && !done && history.isEmpty();
        var prior = before.get("history");
        if (history.size() != prior.size() + 1 || history.size() > 6 || !before.get("plan").equals(after.get("plan")))
            return false;
        for (int i = 0; i < prior.size(); i++) if (!prior.get(i).equals(history.get(i))) return false;
        var item = history.get(prior.size());
        var current = before.get("index");
        if (!answer.equals(item.path("answer").textValue()) || !item.path("prompt").equals(before.get("next"))
                || !item.path("index").equals(current) || !item.path("followup").equals(before.get("followup"))
                || !item.path("feedback").isTextual() || item.path("feedback").asText().isBlank()) return false;
        if (done) return current.intValue() == 3;
        return follow ? !before.get("followup").asBoolean() && index == current.intValue()
                      : index == current.intValue() + 1;
    }

    private static ResponseStatusException conflict() {
        return fail(HttpStatus.CONFLICT, "练习进度已变化，请重新打开查看最新问题");
    }
}
