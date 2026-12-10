package cn.agentplatform.gateway.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** U18 本地登录凭据校验纯函数（台账 v1.214）：PBKDF2 常时比较 + JS/Java 跨语言向量一致。 */
class LocalAuthenticationTest {

    /** 与 scripts/seed-account-mapping.mjs（node crypto.pbkdf2Sync 120000/32/sha256）逐字节一致的向量。 */
    private static final String VECTOR_SALT = "0123456789abcdef0123456789abcdef";
    private static final String VECTOR_HASH = "9a19fad3b53bac1dd0cbe7d48140f9cc3ef7bdbf1c62df7e574bf545d273be17";

    @Test
    void 种子脚本同参向量校验通过且错口令拒绝() {
        assertThat(LocalAuthentication.verify("u18-vector", VECTOR_SALT, VECTOR_HASH)).isTrue();
        assertThat(LocalAuthentication.verify("u18-wrong", VECTOR_SALT, VECTOR_HASH)).isFalse();
        assertThat(LocalAuthentication.verify("U18-VECTOR", VECTOR_SALT, VECTOR_HASH)).isFalse();
    }

    @Test
    void 畸形输入一律判否不抛出() {
        assertThat(LocalAuthentication.verify("x", "zz", "00")).isFalse(); // 非法 hex
        assertThat(LocalAuthentication.verify("x", "", "")).isFalse(); // 空
        assertThat(LocalAuthentication.verify("x", "00", "0")).isFalse(); // 长度不齐
        assertThat(LocalAuthentication.verify("x", null, VECTOR_HASH)).isFalse(); // 空值
    }
}
