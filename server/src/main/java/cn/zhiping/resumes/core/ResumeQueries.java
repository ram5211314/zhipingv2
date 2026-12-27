package cn.zhiping.resumes.core;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** Private projections shared by the read service and the in-process fallback. */
public final class ResumeQueries {
    public static final int BATCH_SIZE = 100;
    private final JdbcTemplate db;

    public ResumeQueries(JdbcTemplate db) {
        this.db = db;
    }

    public record Current(long candidateId, String content, Long version, LocalDateTime updatedAt) {
        public Map<String, Object> view() {
            if (version == 0) return Map.of("content", "", "version", 0L);
            return Map.of("content", content, "version", version, "updated_at", updatedAt);
        }
    }

    public record FileInfo(long candidateId, long id, String name, long size) {
        public Map<String, Object> view() {
            return Map.of("id", id, "name", name, "size", size);
        }
    }

    public record Snapshot(long companyId, long applicationId, long jobId, long candidateId,
                           Long version, Long fileId, String fileName, String content) {}

    public Current current(long owner) {
        var result = db.query("""
                select candidate_id, content, version, updated_at from resumes where candidate_id = ?
                """, (row, n) -> new Current(row.getLong("candidate_id"), row.getString("content"),
                row.getLong("version"), row.getTimestamp("updated_at").toLocalDateTime()), owner);
        return result.isEmpty() ? new Current(owner, "", 0L, null) : result.getFirst();
    }

    public List<FileInfo> files(long owner) {
        return db.query("""
                select candidate_id, id, name, size from resume_files where candidate_id = ? order by id desc
                """, (row, n) -> new FileInfo(row.getLong("candidate_id"), row.getLong("id"),
                row.getString("name"), row.getLong("size")), owner);
    }

    public List<Snapshot> snapshots(long company, List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        if (ids.size() > BATCH_SIZE) throw new IllegalArgumentException("简历批量查询超限");
        var args = new ArrayList<Long>();
        args.add(company);
        args.addAll(ids);
        // Never join the candidate's mutable online resume for a recruiter.
        return db.query("""
                select j.company_id, a.id, a.job_id, a.candidate_id, a.resume_version,
                       a.resume_file_id, f.name, a.resume_snapshot
                from applications a join jobs j on j.id = a.job_id
                join companies c on c.id = j.company_id
                left join resume_files f on f.id = a.resume_file_id and f.candidate_id = a.candidate_id
                where j.company_id = ? and c.status = 'ACTIVE' and a.id in (%s)
                """.formatted(String.join(",", Collections.nCopies(ids.size(), "?"))),
                (r, n) -> new Snapshot(r.getLong("company_id"), r.getLong("id"), r.getLong("job_id"),
                        r.getLong("candidate_id"), r.getObject("resume_version", Long.class),
                        r.getObject("resume_file_id", Long.class), r.getString("name"), r.getString("resume_snapshot")),
                args.toArray());
    }
}
