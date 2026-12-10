package cn.agentplatform.gateway.api;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.ServiceTokens;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * U18 统一登录门户兜底（台账 v1.214）：门户身份缺失时的本机登录入口。
 *
 * <p>口径（负责人 2026-12-10 指示）：门户是入口不是唯一入口——浏览器直开工作台且无门户桥接时，
 * 前端跳转本登录页；凭据校验不走门户即走 {@code gateway.account_mapping} 数据库映射（平台不保存
 * 门户用户口令，映射行分 LOCAL=本机兜底凭据 / PORTAL=仅身份映射两类）。走统一登录接口验权的
 * 完整链路由既有 iam 模式（authority.*）承载；本端点在其不可用时保证"一条路不憋死"。
 *
 * <p>安全：PBKDF2WithHmacSHA256（120000 次）+ 常时比较；凭据错误统一 401，窗口内第 5 次及锁定期统一 429（不区分账号不存在/口令错，
 * 防枚举）；每次尝试落审计日志（不含口令）；行不可删（迁移触发器），停用走 status=DISABLED。
 */
@RestController
public class LocalAuthentication {
    private static final int ITERATIONS = 120_000;
    private static final int KEY_BITS = 256;
    private final JdbcTemplate db;
    private final LocalLoginLimiter limiter;

    @Autowired
    public LocalAuthentication(JdbcTemplate db) {
        this(db, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    LocalAuthentication(JdbcTemplate db, LongSupplier millis) {
        this.db = db;
        this.limiter = new LocalLoginLimiter(millis);
    }

    @PostMapping("/auth/login")
    public Object login(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String username = text(body.get("username"));
        String password = body.get("password") instanceof String p ? p : "";
        if (username.isBlank() || password.isEmpty())
            throw new PlatformException(400, "AUTH_PAYLOAD_INVALID", "请提供账号与密码");
        // 只使用容器解析的对端地址，不自行信任客户端传入的转发头。
        return limiter.attempt(username, request.getRemoteAddr(), () -> authenticate(username, password));
    }

    private Object authenticate(String username, String password) {
        var rows =
                db.queryForList(
                        "select tenant_id,principal_id,display_name,roles,credential_salt,credential_hash"
                                + " from gateway.account_mapping where username=? and status='ACTIVE'",
                        username);
        if (rows.isEmpty() || !verify(password, value(rows.getFirst(), "credential_salt"), value(rows.getFirst(), "credential_hash"))) {
            throw new PlatformException(401, "ACCOUNT_INVALID", "账号或密码不正确");
        }
        var row = rows.getFirst();
        String tenant = value(row, "tenant_id");
        String principal = value(row, "principal_id");
        Set<String> roles =
                Arrays.stream(value(row, "roles").split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toCollection(LinkedHashSet::new));
        if (roles.isEmpty()) throw new PlatformException(409, "ACCOUNT_ROLES_EMPTY", "映射账户未声明角色，请联系管理员");
        Actor actor =
                new Actor(tenant, principal, roles, Map.of("region", Set.of("LOCAL")));
        var response = ApiResponse.ok(
                Map.of(
                        "accessToken",
                        ServiceTokens.userToken(actor, 3600),
                        "tokenType",
                        "Bearer",
                        "expiresIn",
                        3600,
                        "user",
                        Map.of(
                                "tenantId",
                                tenant,
                                "principalId",
                                principal,
                                "name",
                                valueOrDefault(row, "display_name", username),
                                "roles",
                                actor.roles())));
        // 只有签发成功才记录成功事件，使用响应追踪号关联请求，禁止记录令牌或口令。
        org.slf4j.LoggerFactory.getLogger(LocalAuthentication.class)
                .info("本地登录成功 principal={} tenant={} roles={} traceId={}",
                        principal, tenant, roles, response.traceId());
        return response;
    }

    /** PBKDF2 校验：常时比较，防时序侧信道；任何异常/空值一律判否（fail-closed，不抛出、不区分原因）。 */
    static boolean verify(String password, String saltHex, String expectedHex) {
        try {
            var spec =
                    new PBEKeySpec(
                            password.toCharArray(), hex(saltHex), ITERATIONS, KEY_BITS);
            byte[] dk =
                    SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec)
                            .getEncoded();
            return MessageDigest.isEqual(dk, hex(expectedHex));
        } catch (RuntimeException | GeneralSecurityException broken) {
            return false;
        }
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static String text(Object v) {
        return v instanceof String s ? s.trim() : "";
    }

    private static String value(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }

    private static String valueOrDefault(Map<String, Object> row, String key, String fallback) {
        String v = value(row, key);
        return v.isBlank() ? fallback : v;
    }
}
