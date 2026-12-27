package cn.zhiping.jobs.core;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** Shared public projection for the standalone service, the local fallback and the index worker. */
public record JobQuery(String term, String city, String experience, String education, String district,
                       String category, String channel, Long companyId, List<Long> ids) {
    public static final int BATCH_SIZE = 200;
    public static final String VISIBLE = "j.status = 'OPEN' and c.status = 'ACTIVE'";
    public static final String PUBLIC_JOBS = """
            select j.id, j.title, j.salary, j.city, j.experience, j.education, j.skills, j.description,
                j.requirements, j.status, j.updated_at, j.created_at, j.company_id, j.district,
                j.address, j.category, j.channel, c.name as company, c.industry, c.mark
            from jobs j join companies c on c.id = j.company_id
            where """ + " " + VISIBLE;

    public static JobQuery detail(long id) {
        return new JobQuery(null, null, null, null, null, null, null, null, List.of(id));
    }

    public JobQuery withIds(List<Long> batch) {
        return new JobQuery(term, city, experience, education, district, category, channel, companyId, batch);
    }

    public List<Map<String, Object>> read(JdbcTemplate db) {
        // null means no ID filter. An empty search hit list must never select the full catalogue.
        if (ids != null && ids.isEmpty()) return List.of();
        var sql = new StringBuilder(PUBLIC_JOBS);
        var params = new ArrayList<Object>();
        if (term != null && !term.isEmpty()) {
            sql.append(" and locate(lower(?), lower(concat(j.title, ' ', c.name, ' ', j.skills, ' ', j.description))) > 0");
            params.add(term);
        }
        filter(sql, params, "city", city);
        filter(sql, params, "experience", experience);
        filter(sql, params, "education", education);
        filter(sql, params, "district", district);
        filter(sql, params, "category", category);
        filter(sql, params, "channel", channel);
        if (companyId != null && companyId != 0) {
            sql.append(" and j.company_id = ?");
            params.add(companyId);
        }
        if (ids != null) {
            sql.append(" and j.id in (").append(String.join(",", Collections.nCopies(ids.size(), "?"))).append(")");
            params.addAll(ids);
        }
        var rows = db.queryForList(sql.append(" order by j.id").toString(), params.toArray());
        for (var row : rows) {
            row.replaceAll((key, value) -> value instanceof Timestamp time ? time.toLocalDateTime() : value);
        }
        return rows;
    }

    private static void filter(StringBuilder sql, List<Object> params, String column, String value) {
        if (value != null && !value.isEmpty()) {
            sql.append(" and j.").append(column).append(" = ?");
            params.add(value);
        }
    }
}
