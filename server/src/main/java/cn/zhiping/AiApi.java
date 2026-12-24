package cn.zhiping;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(path = "/api/ai", headers = "X-Zhiping-Request=web")
class AiApi {
    private final RecruitmentApi accounts;
    private final ApiSupport data;
    private final RestClient client;

    AiApi(RecruitmentApi accounts, ApiSupport data) {
        this.accounts = accounts;
        this.data = data;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(25));
        client = RestClient.builder().baseUrl(System.getenv().getOrDefault("ZHIPING_AI_URL", "http://127.0.0.1:8091"))
                .requestFactory(factory).defaultHeader("X-Zhiping-Service", "recruitment").build();
    }

    @PostMapping(path = "/{mode}", consumes = "application/json")
    JsonNode analyze(@PathVariable String mode, @RequestBody Map<String, Object> input,
                     HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        var payload = new LinkedHashMap<String, Object>();
        payload.put("mode", ApiSupport.options(mode, Set.of("parse", "match", "chat", "interview"), "功能"));
        payload.put("question", ApiSupport.optional(input.get("question"), 1500, "问题"));
        switch (mode) {
            case "parse" -> {
                if (input.get("file_id") != null) {
                    var file = data.db.query("""
                            select name, data from resume_files where id = ? and candidate_id = ?
                            """, (row, i) -> Map.of("name", row.getString(1), "data", row.getBytes(2)),
                            ApiSupport.id(input.get("file_id")), owner);
                    if (file.isEmpty()) throw ApiSupport.fail(HttpStatus.NOT_FOUND, "找不到附件");
                    payload.put("file", file.getFirst());
                } else {
                    payload.put("resume", ApiSupport.required(input.get("resume"), 12000, "简历内容"));
                }
            }
            case "match" -> {
                var job = data.one("""
                        select j.title,j.requirements,j.skills from jobs j join companies c on j.company_id=c.id
                        where j.id=? and j.status='OPEN' and c.status='ACTIVE'
                        """, ApiSupport.id(input.get("job_id")));
                var rows = data.rows("select content,version from resumes where candidate_id=?", owner);
                if (rows.isEmpty()) throw ApiSupport.fail(HttpStatus.CONFLICT, "请先保存在线简历");
                payload.put("job", job);
                payload.put("resume", rows.getFirst().get("content"));
                payload.put("version", rows.getFirst().get("version"));
            }
            case "interview" -> {
                var application = data.one("""
                        select j.title,j.requirements,j.skills,a.resume_snapshot from applications a
                        join jobs j on j.id=a.job_id where a.id=? and a.candidate_id=?
                        """, ApiSupport.id(input.get("application_id")), owner);
                payload.put("resume", application.remove("resume_snapshot"));
                payload.put("job", application);
                payload.put("turn", input.getOrDefault("turn", 0));
            }
            case "chat" -> {
                payload.put("applications", data.rows("""
                        select j.title,c.name as company,a.status,a.updated_at from applications a
                        join jobs j on j.id=a.job_id join companies c on c.id=j.company_id
                        where a.candidate_id=? order by a.updated_at desc limit 20
                        """, owner));
                payload.put("jobs", data.rows("""
                        select j.title,j.city,j.salary,c.name as company from jobs j join companies c on c.id=j.company_id
                        where j.status='OPEN' and c.status='ACTIVE' order by j.id desc limit 40
                        """));
            }
        }
        try {
            return client.post().uri("/analyze").body(payload).retrieve().body(JsonNode.class);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().is4xxClientError()) {
                throw ApiSupport.fail(HttpStatus.UNPROCESSABLE_ENTITY, "请核对输入。附件需为可提取文字的 PDF、DOCX 或 UTF-8 文本。");
            }
            throw ApiSupport.fail(HttpStatus.BAD_GATEWAY, "分析暂时不可用，请稍后重试");
        } catch (RestClientException ex) {
            throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "求职助手暂时离线，仍可手动编辑和投递。");
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ResponseEntity<Map<String, String>> error(ResponseStatusException ex) {
        return org.springframework.http.ResponseEntity.status(ex.getStatusCode())
                .body(Map.of("message", ex.getReason() == null ? "分析失败" : ex.getReason()));
    }
}
