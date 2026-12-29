package cn.zhiping;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
    private final ResumeStorage files;
    private final ResumeReader resumes;
    private final ObjectProvider<ParseTasks> tasks;
    private final RestClient client;
    private final CandidateChat chat;
    private final InterviewPractice practice;
    private final ResumeRecommendations recommendations;
    private final TransactionTemplate transactions;

    AiApi(RecruitmentApi accounts, ApiSupport data, ResumeStorage files, ObjectProvider<ParseTasks> tasks,
          PlatformTransactionManager manager, ResumeReader resumes, CandidateChat chat, InterviewPractice practice,
          ResumeRecommendations recommendations) {
        this.recommendations = recommendations;
        this.practice = practice;
        this.chat = chat;
        this.resumes = resumes;
        this.accounts = accounts;
        this.data = data;
        this.files = files;
        this.tasks = tasks;
        transactions = new TransactionTemplate(manager);
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(25));
        var builder = HttpTrace.client("ai").baseUrl(System.getenv().getOrDefault("ZHIPING_AI_URL", "http://127.0.0.1:8091"))
                .requestFactory(factory).defaultHeader("X-Zhiping-Service", "recruitment");
        var token = System.getenv("ZHIPING_SERVICE_TOKEN");
        if (token != null && !token.isEmpty()) builder.defaultHeader("X-Zhiping-Service-Token", token);
        client = builder.build();
    }

    @GetMapping("/draft")
    ResponseEntity<JsonNode> draft(HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        var response = draftRequest(() -> client.get().uri("/drafts/{owner}", owner)
                .retrieve().body(JsonNode.class));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @DeleteMapping("/draft/{id}")
    Map<String, Boolean> discardDraft(@PathVariable String id, HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        checkDraftId(id);
        return transactions.execute(status -> {
            data.one("select id from accounts where id=? for update", owner);
            if (!deleteDraft(owner, id)) throw missingDraft();
            return Map.of("deleted", true);
        });
    }

    @PostMapping(path = "/draft/{id}/confirm", consumes = "application/json")
    Map<String, Object> confirmDraft(@PathVariable String id, @RequestBody Map<String, Object> input,
                                     HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        checkDraftId(id);
        String content = ApiSupport.required(input.get("content"), 12000, "简历");
        var saved = transactions.execute(status -> {
            data.one("select id from accounts where id=? for update", owner);
            var draft = draftRequest(() -> client.get().uri("/drafts/{owner}?draft_id={id}", owner, id)
                    .retrieve().body(JsonNode.class)).path("draft");
            if (!draft.isObject()) throw missingDraft();
            var version = draft.path("base_version");
            if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) {
                throw ApiSupport.fail(HttpStatus.BAD_GATEWAY, "草稿版本无效，请重新解析");
            }
            return accounts.saveResume(new RecruitmentApi.Resume(content, version.longValue(), owner), request);
        });
        try {
            deleteDraft(owner, id);
        } catch (ResponseStatusException ignored) {
            // The online version is committed. Its version check blocks reuse until the draft expires.
        }
        return saved;
    }

    private static void checkDraftId(String id) {
        if (!id.matches("[0-9a-f]{32}")) throw missingDraft();
    }

    private static ResponseStatusException missingDraft() {
        return ApiSupport.fail(HttpStatus.NOT_FOUND, "草稿已过期、被替换或已移除，请重新打开解析面板");
    }

    private boolean deleteDraft(long owner, String id) {
        return draftRequest(() -> client.delete().uri("/drafts/{owner}/{id}", owner, id)
                .retrieve().body(JsonNode.class)).path("deleted").asBoolean();
    }

    private JsonNode draftRequest(Supplier<JsonNode> request) {
        try {
            var response = request.get();
            if (response != null) return response;
        } catch (RestClientException ignored) {
            // Keep private store and connection details in the internal service.
        }
        throw ApiSupport.fail(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法访问解析草稿，请稍后重试");
    }

    @PostMapping(path = "/parse/tasks", consumes = "application/json")
    ResponseEntity<Map<String, Object>> submitParse(@RequestBody Map<String, Object> input, HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        var task = parseTasks().submit(owner, ApiSupport.id(input.get("file_id")));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(task);
    }

    @GetMapping("/parse/tasks/{id}")
    ResponseEntity<Map<String, Object>> readParse(@PathVariable String id, HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(parseTasks().read(owner, id));
    }

    @GetMapping("/parse/tasks/latest")
    ResponseEntity<Map<String, Object>> latestParse(@RequestParam(name = "file_id", required = false) String fileId,
                                                     HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(parseTasks().latest(owner, fileId == null ? null : ApiSupport.id(fileId)));
    }

    @PostMapping(path = "/parse/tasks/{id}/confirm", consumes = "application/json")
    ResponseEntity<Map<String, Object>> confirmParse(@PathVariable String id, @RequestBody Map<String, Object> input,
                                                       HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        String content = ApiSupport.required(input.get("content"), 12000, "简历");
        var saved = parseTasks().confirm(owner, id,
                version -> accounts.saveResume(new RecruitmentApi.Resume(content, version, owner), request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(saved);
    }

    @DeleteMapping("/parse/tasks/{id}")
    Map<String, Boolean> discardParse(@PathVariable String id, HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        parseTasks().discard(owner, id);
        return Map.of("deleted", true);
    }

    private ParseTasks parseTasks() {
        var service = tasks.getIfAvailable();
        if (service == null) throw ApiSupport.fail(HttpStatus.NOT_IMPLEMENTED, "异步解析未启用");
        return service;
    }

    JsonNode parseUploaded(ParseTasks.Work work) {
        var result = requestAnalysis(Map.of("mode", "parse", "version", work.baseVersion(), "local_only", true,
                "file", filePayload(work.owner(), work.fileId())));
        if (result == null || !result.isObject() || !result.path("draft").isTextual()) {
            throw ApiSupport.fail(HttpStatus.BAD_GATEWAY, "分析暂时不可用，请稍后重试");
        }
        return result;
    }

    private Map<String, Object> filePayload(long owner, long fileId) {
        var file = files.owned(fileId, owner);
        return Map.of("name", file.name(), "data", file.bytes());
    }

    @PostMapping(path = "/chat", consumes = "application/json")
    ResponseEntity<CandidateChat.Answer> answer(@RequestBody CandidateChat.Question question, HttpServletRequest request) {
        var result = chat.answer(question, () -> accounts.role(request, "CANDIDATE").id(), client);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/chat/verify", consumes = "application/json")
    ResponseEntity<Map<String, Boolean>> verify(@RequestBody CandidateChat.Verification input, HttpServletRequest request) {
        chat.verify(accounts.role(request, "CANDIDATE").id(), input.citations());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("valid", true));
    }

    @PostMapping(path = "/recommendations", consumes = "application/json")
    ResponseEntity<JsonNode> recommend(@RequestBody JsonNode input, HttpServletRequest request) {
        var result = recommendations.find(input, () -> accounts.role(request, "CANDIDATE").id(), client);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/recommendations/verify", consumes = "application/json")
    ResponseEntity<Map<String, Object>> verifyReport(@RequestBody JsonNode input, HttpServletRequest request) {
        var result = recommendations.verify(input, accounts.role(request, "CANDIDATE").id());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/interview", consumes = "application/json")
    ResponseEntity<JsonNode> interview(@RequestBody Map<String, Object> input, HttpServletRequest request) {
        var result = practice.step(input, () -> accounts.role(request, "CANDIDATE").id(), client);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/{mode}", consumes = "application/json")
    JsonNode analyze(@PathVariable String mode, @RequestBody Map<String, Object> input,
                     HttpServletRequest request) {
        long owner = accounts.role(request, "CANDIDATE").id();
        var payload = new LinkedHashMap<String, Object>();
        payload.put("mode", ApiSupport.options(mode, Set.of("parse", "match"), "功能"));
        payload.put("question", ApiSupport.optional(input.get("question"), 1500, "问题"));
        switch (mode) {
            case "parse" -> {
                payload.put("owner_id", owner);
                var versions = data.db.queryForList("select version from resumes where candidate_id=?", Long.class, owner);
                payload.put("version", versions.isEmpty() ? 0L : versions.getFirst());
                if (input.get("file_id") != null) {
                    payload.put("file", filePayload(owner, ApiSupport.id(input.get("file_id"))));
                } else {
                    payload.put("resume", ApiSupport.required(input.get("resume"), 12000, "简历内容"));
                }
            }
            case "match" -> {
                long jobId = ApiSupport.id(input.get("job_id"));
                var job = matchJob(jobId);
                var resume = resumes.current(owner).value();
                if (resume.version() == 0) throw ApiSupport.fail(HttpStatus.CONFLICT, "请先保存在线简历");
                payload.put("owner_id", owner);
                payload.put("local_only", true);
                payload.put("job", job);
                payload.put("resume", resume.content());
                payload.put("version", resume.version());
                JsonNode match = requestAnalysis(payload);
                // Recheck after the remote call. Do not hold a lock during analysis.
                if (accounts.role(request, "CANDIDATE").id() != owner
                        || !job.equals(matchJob(jobId))
                        || !resume.equals(resumes.inTransaction(owner))) {
                    throw ApiSupport.fail(HttpStatus.CONFLICT, "职位或简历已更新，请重新查看匹配依据");
                }
                return MatchEvidence.verify(match, job, resume);
            }
        }
        return requestAnalysis(payload);
    }

    private Map<String, Object> matchJob(long jobId) {
        return data.one("""
                select j.title,j.requirements,j.skills from jobs j join companies c on j.company_id=c.id
                where j.id=? and
                """ + RecruitmentApi.PUBLIC_JOB, jobId);
    }

    private JsonNode requestAnalysis(Map<String, Object> payload) {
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
        return org.springframework.http.ResponseEntity.status(ex.getStatusCode()).cacheControl(CacheControl.noStore())
                .body(Map.of("message", ex.getReason() == null ? "分析失败" : ex.getReason()));
    }
}
