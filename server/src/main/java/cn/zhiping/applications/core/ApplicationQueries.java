package cn.zhiping.applications.core;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** Application metadata shared by the read service and the in-process fallback. */
public final class ApplicationQueries {
    private final JdbcTemplate db;

    public ApplicationQueries(JdbcTemplate db) {
        this.db = db;
    }

    public record Candidate(long id, long candidateId, String status, LocalDateTime appliedAt, LocalDateTime updatedAt,
                            Long resumeVersion, Long fileId, long jobId, long companyId, String title, String salary,
                            String city, String district, String education, String experience, String company,
                            String mark, List<Event> history) {
        public Map<String, Object> view() {
            var row = applicationView(id, status, appliedAt, updatedAt, resumeVersion, fileId, jobId);
            row.put("company_id", companyId);
            row.put("title", title);
            row.put("salary", salary);
            row.put("city", city);
            row.put("district", district);
            row.put("education", education);
            row.put("experience", experience);
            row.put("company", company);
            row.put("mark", mark);
            var events = new ArrayList<Map<String, Object>>(history.size());
            for (var event : history) events.add(event.view());
            row.put("history", events);
            return row;
        }
    }

    public record Event(long id, long applicationId, String status, LocalDateTime changedAt, String note) {
        private Map<String, Object> view() {
            var row = new LinkedHashMap<String, Object>();
            row.put("application_id", applicationId);
            row.put("status", status);
            row.put("changed_at", changedAt);
            row.put("note", note);
            return row;
        }
    }

    public record Applicant(long id, String status, LocalDateTime appliedAt, LocalDateTime updatedAt,
                            Long resumeVersion, Long fileId, long jobId, String title, long companyId, String company,
                            long candidateId, String candidate) {
        public Map<String, Object> view() {
            var row = applicationView(id, status, appliedAt, updatedAt, resumeVersion, fileId, jobId);
            row.put("title", title);
            row.put("company_id", companyId);
            row.put("company", company);
            row.put("candidate_id", candidateId);
            row.put("candidate", candidate);
            return row;
        }
    }

    public List<Candidate> candidates(long owner) {
        return db.query("""
                select a.id, a.candidate_id, a.status, a.applied_at, a.updated_at, a.resume_version,
                    a.resume_file_id as file_id, j.id as job_id, j.company_id, j.title, j.salary, j.city,
                    j.district, j.education, j.experience, c.name as company, c.mark, e.id as event_id,
                    e.application_id as event_application_id, e.status as event_status, e.changed_at, e.note
                from applications a join jobs j on j.id = a.job_id join companies c on c.id = j.company_id
                left join application_events e on e.application_id = a.id
                where a.candidate_id = ? order by a.applied_at desc, a.id desc, e.id
                """, r -> {
            var rows = new ArrayList<Candidate>();
            Candidate current = null;
            while (r.next()) {
                long id = r.getLong("id");
                if (current == null || current.id() != id) {
                    current = new Candidate(id, r.getLong("candidate_id"), r.getString("status"),
                            r.getTimestamp("applied_at").toLocalDateTime(), r.getTimestamp("updated_at").toLocalDateTime(),
                            r.getObject("resume_version", Long.class), r.getObject("file_id", Long.class),
                            r.getLong("job_id"), r.getLong("company_id"), r.getString("title"), r.getString("salary"),
                            r.getString("city"), r.getString("district"), r.getString("education"),
                            r.getString("experience"), r.getString("company"), r.getString("mark"), new ArrayList<>());
                    rows.add(current);
                }
                Long eventId = r.getObject("event_id", Long.class);
                if (eventId != null) {
                    current.history().add(new Event(eventId, r.getLong("event_application_id"),
                            r.getString("event_status"), r.getTimestamp("changed_at").toLocalDateTime(), r.getString("note")));
                }
            }
            return rows;
        }, owner);
    }

    public List<Applicant> applicants(long company, String status, Long jobId) {
        var sql = new StringBuilder("""
                select a.id, a.status, a.applied_at, a.updated_at, a.resume_version, a.resume_file_id as file_id,
                    j.id as job_id, j.title, j.company_id, co.name as company, c.id as candidate_id,
                    c.display_name as candidate
                from applications a join jobs j on j.id = a.job_id join accounts c on c.id = a.candidate_id
                join companies co on co.id = j.company_id and co.status = 'ACTIVE'
                where j.company_id = ?
                """);
        var args = new ArrayList<Object>();
        args.add(company);
        if (hasStatus(status)) {
            sql.append(" and a.status = ?");
            args.add(status);
        }
        if (jobId != null) {
            sql.append(" and j.id = ?");
            args.add(jobId);
        }
        sql.append(" order by a.applied_at desc, a.id desc");
        return db.query(sql.toString(), (r, n) -> new Applicant(r.getLong("id"), r.getString("status"),
                r.getTimestamp("applied_at").toLocalDateTime(), r.getTimestamp("updated_at").toLocalDateTime(),
                r.getObject("resume_version", Long.class), r.getObject("file_id", Long.class),
                r.getLong("job_id"), r.getString("title"), r.getLong("company_id"), r.getString("company"),
                r.getLong("candidate_id"), r.getString("candidate")), args.toArray());
    }

    public static boolean validCandidates(List<Candidate> rows, long owner) {
        if (rows == null || owner <= 0) return false;
        var ids = new HashSet<Long>();
        var eventIds = new HashSet<Long>();
        for (var row : rows) {
            if (row == null || row.candidateId() != owner || !ids.add(row.id()) || row.companyId() <= 0
                    || !validApplication(row.id(), row.jobId(), row.status(), row.appliedAt(), row.updatedAt(),
                            row.resumeVersion(), row.fileId())
                    || !hasText(row.title()) || !hasText(row.company()) || row.salary() == null || row.city() == null
                    || row.district() == null || row.education() == null || row.experience() == null || row.mark() == null
                    || row.history() == null) return false;

            long lastEventId = 0;
            for (var event : row.history()) {
                if (event == null || event.id() <= lastEventId || !eventIds.add(event.id())
                        || event.applicationId() != row.id() || !validStatus(event.status())
                        || event.changedAt() == null || event.note() == null) return false;
                lastEventId = event.id();
            }
            if (!row.history().isEmpty() && !row.status().equals(row.history().getLast().status())) return false;
        }
        return true;
    }

    public static boolean validApplicants(List<Applicant> rows, long company, String status, Long jobId) {
        if (rows == null || company <= 0 || (jobId != null && jobId <= 0)
                || (hasStatus(status) && !validStatus(status))) return false;
        var ids = new HashSet<Long>();
        for (var row : rows) {
            if (row == null || row.companyId() != company || row.candidateId() <= 0 || !ids.add(row.id())
                    || (jobId != null && row.jobId() != jobId) || (hasStatus(status) && !status.equals(row.status()))
                    || !validApplication(row.id(), row.jobId(), row.status(), row.appliedAt(), row.updatedAt(),
                            row.resumeVersion(), row.fileId())
                    || !hasText(row.title()) || !hasText(row.company()) || !hasText(row.candidate())) return false;
        }
        return true;
    }

    private static boolean validApplication(long id, long jobId, String status, LocalDateTime appliedAt,
                                            LocalDateTime updatedAt, Long resumeVersion, Long fileId) {
        return id > 0 && jobId > 0 && validStatus(status) && appliedAt != null && updatedAt != null
                && !updatedAt.isBefore(appliedAt)
                && (resumeVersion == null || (resumeVersion > 0 && fileId == null)) && (fileId == null || fileId > 0);
    }

    private static boolean validStatus(String status) {
        return status != null && ApplicationCommands.STATUSES.contains(status);
    }

    private static boolean hasStatus(String status) {
        return status != null && !status.isEmpty();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static Map<String, Object> applicationView(long id, String status, LocalDateTime appliedAt,
                                                       LocalDateTime updatedAt, Long resumeVersion, Long fileId, long jobId) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", id);
        row.put("status", status);
        row.put("applied_at", appliedAt);
        row.put("updated_at", updatedAt);
        row.put("resume_version", resumeVersion);
        row.put("file_id", fileId);
        row.put("job_id", jobId);
        return row;
    }
}
