package cn.zhiping;

import java.util.List;
import java.util.Locale;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@Profile("redis")
final class LoginLimit {
    private static final DefaultRedisScript<Long> ATTEMPT = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            return n
            """, Long.class);
    private final StringRedisTemplate redis;

    LoginLimit(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void check(String username) {
        String key = "zhiping:v2:login:" + username.strip().toLowerCase(Locale.ROOT);
        Long count = redis.execute(ATTEMPT, List.of(key));
        if (count == null || count > 20) {
            throw ApiSupport.fail(HttpStatus.TOO_MANY_REQUESTS, "登录尝试过于频繁，请一分钟后重试");
        }
    }
}
