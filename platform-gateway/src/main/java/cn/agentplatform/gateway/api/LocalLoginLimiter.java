package cn.agentplatform.gateway.api;

import cn.agentplatform.common.Digest;
import cn.agentplatform.common.PlatformException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 单实例兜底入口。进程重启清零，横向扩容前需共享同一原子计数。 */
final class LocalLoginLimiter {
    private static final Logger AUDIT = LoggerFactory.getLogger(LocalLoginLimiter.class);
    private static final long WINDOW = Duration.ofMinutes(15).toMillis();
    private static final int LIMIT = 5;
    private static final int MAX_KEYS_PER_BUCKET = 1024;
    private record Key(String usernameHash, String ip) {}

    private final LongSupplier millis;
    private final List<LinkedHashMap<Key, ArrayDeque<Long>>> buckets =
            Stream.generate(() -> new LinkedHashMap<Key, ArrayDeque<Long>>()).limit(256).toList();

    LocalLoginLimiter(LongSupplier millis) {
        this.millis = millis;
    }

    Object attempt(String username, String ip, Supplier<Object> authenticate) {
        Key key = new Key(Digest.sha256(username), ip);
        var bucket = buckets.get(Math.floorMod(key.hashCode(), buckets.size()));
        // 同键从检查到验密及清零串行，避免并发请求越过第 5 次；其他桶可并行。
        synchronized (bucket) {
            long cutoff = millis.getAsLong() - WINDOW;
            // 按最后一次失败排序，惰性回收。锁定期内拒绝不刷新时间。
            while (!bucket.isEmpty() && bucket.firstEntry().getValue().getLast() <= cutoff)
                bucket.pollFirstEntry();
            var failures = bucket.get(key);
            if (failures != null && failures.size() == LIMIT)
                throw limited("LOCAL_LOGIN_BLOCKED", key);
            // 随机账号不能无限占用内存，也不能通过挤出仍有效的锁定记录绕过限制。
            if (failures == null && bucket.size() >= MAX_KEYS_PER_BUCKET)
                throw limited("LOCAL_LOGIN_CAPACITY", key);
            try {
                Object result = authenticate.get();
                bucket.remove(key);
                return result;
            } catch (PlatformException e) {
                if (!"ACCOUNT_INVALID".equals(e.code())) throw e;
                long failedAt = millis.getAsLong();
                if (failures == null) failures = new ArrayDeque<>(LIMIT);
                while (!failures.isEmpty() && failures.getFirst() <= failedAt - WINDOW)
                    failures.removeFirst();
                failures.addLast(failedAt);
                bucket.putLast(key, failures);
                if (failures.size() == LIMIT) throw limited("LOCAL_LOGIN_LOCKED", key);
                AUDIT.warn("LOCAL_LOGIN_FAILED usernameHash={} ip={}", key.usernameHash(), ip);
                throw e;
            }
        }
    }

    private static PlatformException limited(String event, Key key) {
        AUDIT.warn("{} usernameHash={} ip={}", event, key.usernameHash(), key.ip());
        return new PlatformException(429, "LOGIN_RATE_LIMITED", "登录尝试过多，请稍后重试");
    }
}
