package cn.zhiping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Apply deployment credentials after seeding, before accepting any client requests. */
@Component
@Order(20)
class AccessMode implements ApplicationRunner {
    static final String DEMO_PASSWORD = "demo-zhire";
    private static final Map<String, String> ROLES = Map.of(
            "admin", "ADMIN", "candidate", "CANDIDATE", "qinghe.hr", "RECRUITER", "xinghe.hr", "RECRUITER");
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder;
    private final boolean controlled;
    private final Path credentials;

    AccessMode(JdbcTemplate db, BCryptPasswordEncoder encoder,
               @Value("${zhiping.access:demo}") String mode,
               @Value("${zhiping.accounts-file:/run/zhiping/accounts}") String path) {
        this.db = db;
        this.encoder = encoder;
        this.credentials = Path.of(path);
        this.controlled = switch (mode) {
            case "https" -> true;
            case "demo" -> false;
            default -> throw new IllegalStateException("未知的登录模式");
        };
    }

    boolean controlled() { return controlled; }
    boolean allowed(String username) { return !controlled || ROLES.containsKey(username); }
    String seedHash() { return encoder.encode(controlled ? UUID.randomUUID().toString() : DEMO_PASSWORD); }

    @Override
    @Transactional(rollbackFor = IOException.class)
    public void run(ApplicationArguments args) throws IOException {
        boolean migrated = db.queryForObject(
                "select count(*) from demo_migrations where name='controlled-access-v1'", Integer.class) > 0;
        if (!controlled) {
            if (migrated) throw new IllegalStateException("此数据库已启用受控访问，请使用 HTTPS 配置启动");
            return;
        }
        Map<String, String> passwords = readCredentials();
        for (var row : db.queryForList("select id,username,role,password_hash from accounts for update")) {
            String username = (String) row.get("username");
            String current = (String) row.get("password_hash");
            String next = passwords.remove(username);
            if (next == null) {
                // Sample applicants remain visible in the recruiting history but cannot sign in.
                if (migrated) continue;
                next = UUID.randomUUID().toString();
            } else {
                if (!ROLES.get(username).equals(row.get("role"))) throw new IllegalStateException("受控账号角色不符");
                if (migrated && encoder.matches(next, current)) continue;
            }
            db.update("update accounts set password_hash=?,session_version=session_version+1 where id=?",
                    encoder.encode(next), row.get("id"));
        }
        if (!passwords.isEmpty()) throw new IllegalStateException("缺少受控账号");
        if (!migrated) db.update("insert into demo_migrations(name) values ('controlled-access-v1')");
    }

    private Map<String, String> readCredentials() throws IOException {
        var passwords = new HashMap<String, String>();
        for (String line : Files.readAllLines(credentials)) {
            String[] pair = line.split("=", 2);
            if (pair.length != 2 || !ROLES.containsKey(pair[0]) || !pair[1].matches("[0-9a-f]{32,64}")
                    || passwords.putIfAbsent(pair[0], pair[1]) != null) {
                throw new IllegalStateException("账号配置格式错误");
            }
        }
        if (!passwords.keySet().equals(ROLES.keySet()) || new HashSet<>(passwords.values()).size() != ROLES.size()) {
            throw new IllegalStateException("账号配置缺失或密码重复");
        }
        return passwords;
    }
}
