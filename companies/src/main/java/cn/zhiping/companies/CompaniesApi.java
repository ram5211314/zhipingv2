package cn.zhiping.companies;

import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CompaniesApi {
    private final JdbcTemplate db;

    CompaniesApi(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/health")
    ResponseEntity<Health> health() {
        try {
            db.queryForList("select id from companies limit 1", Long.class);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Health("UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                    .body(new Health("DOWN"));
        }
    }

    @GetMapping("/internal/companies/{id}")
    ResponseEntity<CompanyStatus> find(@PathVariable long id) {
        var companies = db.query("select id, status from companies where id = ?",
                (row, index) -> new CompanyStatus(row.getLong("id"), row.getString("status")), id);
        return companies.isEmpty() ? ResponseEntity.notFound().build() : ResponseEntity.ok(companies.getFirst());
    }

    @GetMapping("/internal/companies")
    List<DirectoryCompany> directory() {
        return db.query("""
                select id, name, industry, mark, intro, address, size, status
                from companies
                where status = 'ACTIVE'
                order by id
                """, (row, index) -> new DirectoryCompany(row.getLong("id"), row.getString("name"),
                row.getString("industry"), row.getString("mark"), row.getString("intro"),
                row.getString("address"), row.getString("size"), row.getString("status"), ""));
    }

    record Health(String status) {}

    record CompanyStatus(long id, String status) {}

    record DirectoryCompany(long id, String name, String industry, String mark, String intro,
                            String address, String size, String status, String reason) {}
}
