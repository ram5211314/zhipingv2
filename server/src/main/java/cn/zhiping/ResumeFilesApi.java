package cn.zhiping;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static cn.zhiping.ApiSupport.*;

@RestController
@RequestMapping(path = "/api", headers = "X-Zhiping-Request=web")
class ResumeFilesApi {
    private final RecruitmentApi recruitment;
    private final ResumeStorage storage;

    ResumeFilesApi(RecruitmentApi recruitment, ResumeStorage storage) {
        this.recruitment = recruitment;
        this.storage = storage;
    }

    @PostMapping(path = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> upload(@RequestParam("file") MultipartFile file, HttpServletRequest request) throws IOException {
        var user = recruitment.role(request, "CANDIDATE");
        if (file.isEmpty() || file.getSize() > ResumeStorage.MAX_FILE_SIZE) {
            throw fail(HttpStatus.BAD_REQUEST, "请选择 10 MB 以内的非空简历附件");
        }
        String name = required(file.getOriginalFilename(), 200, "文件名")
                .replace('\\', '/').replaceAll("^.*/", "").replaceAll("[\\p{Cntrl}]", "");
        required(name, 200, "文件名");
        byte[] data = file.getBytes();
        String contentType = fileType(name, data);
        long id = storage.save(user.id(), name, contentType, data);
        return Map.of("ok", true, "id", id, "name", name, "size", data.length);
    }

    @GetMapping("/files/{id}")
    ResponseEntity<byte[]> download(@PathVariable long id, HttpServletRequest request) {
        var user = recruitment.role(request, "CANDIDATE");
        return file(storage.owned(id, user.id()));
    }

    @GetMapping("/applications/{id}/file")
    ResponseEntity<byte[]> applicationFile(@PathVariable long id, HttpServletRequest request) {
        var account = recruitment.user(request);
        if ("RECRUITER".equals(account.role())) {
            var recruiter = recruitment.role(request, "RECRUITER");
            return file(storage.recruiterApplication(id, recruiter.companyId()));
        }
        RecruitmentApi.requireRole(account, "CANDIDATE");
        return file(storage.candidateApplication(id, account.id()));
    }

    private ResponseEntity<byte[]> file(ResumeStorage.Attachment file) {
        String disposition = ContentDisposition.attachment().filename(file.name(), StandardCharsets.UTF_8).build().toString();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(file.type())).body(file.bytes());
    }

    private String fileType(String name, byte[] data) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf") && startsWith(data, "%PDF-".getBytes(StandardCharsets.US_ASCII))) {
            return "application/pdf";
        }
        if (lower.endsWith(".docx") && startsWith(data, new byte[]{'P', 'K', 3, 4})) {
            return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        }
        if (lower.endsWith(".doc") && startsWith(data, new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0})) {
            return "application/msword";
        }
        if (lower.endsWith(".txt") || lower.endsWith(".md")) {
            try {
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
                if (text.indexOf(0) < 0 && !text.isBlank()) return "text/plain";
            } catch (CharacterCodingException ignored) {
                // Text resumes must have a usable UTF-8 representation.
            }
        }
        throw fail(HttpStatus.BAD_REQUEST, "附件需为有效的 PDF、Word 或 UTF-8 文本文件");
    }

    private boolean startsWith(byte[] data, byte[] prefix) {
        return data.length >= prefix.length && Arrays.equals(data, 0, prefix.length, prefix, 0, prefix.length);
    }
}
