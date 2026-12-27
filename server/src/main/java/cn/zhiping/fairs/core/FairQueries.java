package cn.zhiping.fairs.core;

import cn.zhiping.fairs.core.FairStore.Actor;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

public final class FairQueries {
    private FairQueries() {}

    public record Attendee(long id, String name, String username, LocalDateTime joinedAt) {}
    public record Fair(long id, String title, String place, LocalDateTime time, String status, List<Long> companies,
                       long count, Long joinedBy, List<Attendee> attendees) {
        public Map<String, Object> view() {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", id);
            row.put("title", title);
            row.put("place", place);
            row.put("time", time);
            row.put("status", status);
            row.put("company_ids", companies);
            row.put("count", count);
            row.put("joined", joinedBy != null);
            if (attendees != null) {
                row.put("attendees", attendees.stream().map(a -> Map.of("id", a.id(), "name", a.name(),
                        "username", a.username(), "joined_at", a.joinedAt())).toList());
            }
            return row;
        }
    }

    // All queries run in the same snapshot. Only the management query reads names.
    static List<Fair> list(JdbcTemplate db, Actor actor) {
        boolean manage = actor != null && actor.manage();
        long candidate = actor == null || manage ? 0 : actor.id();
        String visible = manage ? "" : " where f.status in ('OPEN','LIVE')";
        var rows = new LinkedHashMap<Long, Fair>();
        db.query("""
                select f.id,f.title,f.place,f.event_time,f.status,
                (select count(*) from fair_members m where m.fair_id=f.id) as total,
                (select m.candidate_id from fair_members m where m.fair_id=f.id and m.candidate_id=?) as joined_by
                from fairs f
                """ + visible + " order by f.event_time,f.id", (RowCallbackHandler) r -> {
            long id = r.getLong("id");
            rows.put(id, new Fair(id, r.getString("title"), r.getString("place"),
                    r.getTimestamp("event_time").toLocalDateTime(), r.getString("status"), new ArrayList<>(),
                    r.getLong("total"), r.getObject("joined_by", Long.class), manage ? new ArrayList<>() : null));
        }, candidate);
        if (rows.isEmpty()) return List.of();
        db.query("""
                select fc.fair_id,fc.company_id from fair_companies fc join fairs f on f.id=fc.fair_id
                join companies c on c.id=fc.company_id
                """ + visible + (manage ? "" : " and c.status='ACTIVE'") + " order by fc.fair_id,fc.company_id",
                (RowCallbackHandler) r -> rows.get(r.getLong(1)).companies().add(r.getLong(2)));
        if (manage) {
            db.query("""
                    select m.fair_id,a.id,a.display_name,a.username,m.joined_at
                    from fair_members m join accounts a on a.id=m.candidate_id
                    order by m.fair_id,m.joined_at,a.id
                    """, (RowCallbackHandler) r -> rows.get(r.getLong(1)).attendees().add(
                    new Attendee(r.getLong(2), r.getString(3), r.getString(4), r.getTimestamp(5).toLocalDateTime())));
        }
        return List.copyOf(rows.values());
    }

    public static boolean valid(List<Fair> rows, Actor actor) {
        if (rows == null) return false;
        boolean manage = actor != null && actor.manage();
        var ids = new HashSet<Long>();
        for (var f : rows) {
            if (f == null || f.id() <= 0 || !ids.add(f.id()) || f.title() == null || f.title().isBlank()
                    || f.place() == null || f.place().isBlank() || f.time() == null || f.status() == null
                    || !FairStore.STATES.contains(f.status()) || f.count() < 0 || f.companies() == null
                    || f.companies().stream().anyMatch(id -> id == null || id <= 0)
                    || new HashSet<>(f.companies()).size() != f.companies().size()) return false;
            if (f.joinedBy() != null && (actor == null || manage || actor.id() != f.joinedBy() || f.count() == 0)) {
                return false;
            }
            if (manage) {
                if (f.attendees() == null || f.attendees().size() != f.count()) return false;
                var people = new HashSet<Long>();
                for (var person : f.attendees()) {
                    if (person == null || person.id() <= 0 || !people.add(person.id()) || person.name() == null
                            || person.username() == null || person.joinedAt() == null) return false;
                }
            } else if (f.attendees() != null || !("OPEN".equals(f.status()) || "LIVE".equals(f.status()))) return false;
        }
        return true;
    }
}
