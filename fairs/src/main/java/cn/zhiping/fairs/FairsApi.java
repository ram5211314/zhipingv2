package cn.zhiping.fairs;

import cn.zhiping.fairs.core.FairQueries.Fair;
import cn.zhiping.fairs.core.FairStore;
import cn.zhiping.fairs.core.FairStore.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class FairsApi {
    private final FairStore store;
    private final JdbcTemplate db;

    FairsApi(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper mapper) {
        this.db = db;
        store = new FairStore(db, manager, mapper, true);
    }

    @GetMapping("/health")
    ResponseEntity<Map<String, String>> health() {
        try {
            db.queryForList("select id from fairs limit 1");
            db.queryForList("select fair_id from fair_operations limit 1");
            return ResponseEntity.ok(Map.of("status", "UP"));
        } catch (DataAccessException e) {
            return ResponseEntity.status(503).body(Map.of("status", "DOWN"));
        }
    }

    @GetMapping("/internal/fairs")
    List<Fair> publicList() { return store.list(null); }

    @PostMapping("/internal/fairs/list")
    List<Fair> list(@RequestBody Actor actor) { return store.list(actor); }

    @PostMapping("/internal/fairs/join")
    Result join(@RequestBody Registration registration) { return store.join(registration); }

    @PostMapping("/internal/fairs/save")
    Result save(@RequestBody Save save) { return store.save(save); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> rejected(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason()));
    }
}
