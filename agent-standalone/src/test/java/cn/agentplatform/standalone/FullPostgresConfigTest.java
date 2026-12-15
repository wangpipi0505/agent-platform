package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FullPostgresConfigTest {
    @TempDir Path root;

    @Test
    void readingConfigurationDoesNotResolveCredentialsOrOpenAConnection() {
        var config = FullPostgres.read(settings().put("host", "database.example.invalid"), root);
        assertEquals("FULL_POSTGRES_SCHEMA_UNPREPARED", assertThrows(InstallRejected.class, config::open).code());
        var lite = new RuntimeInstaller.Installation("tenant", "app", "sha256:" + "a".repeat(64),
                "sha256:" + "b".repeat(64), "sha256:" + "c".repeat(64), "lite", 1, true);
        assertEquals("FULL_POSTGRES_CANDIDATE_INVALID",
                assertThrows(InstallRejected.class, () -> config.prepare(lite)).code());
    }

    @Test
    void requiresCertificateVerificationOutsideLiteralLoopback() {
        assertNotNull(FullPostgres.read(settings().put("host", "database.example.invalid"), root));
        assertNotNull(FullPostgres.read(settings().put("host", "::1").put("sslMode", "disable"), root));
        for (String host : new String[]{"localhost", "192.0.2.10", "database.example.invalid"}) {
            assertInvalid(settings().put("host", host).put("sslMode", "disable"));
        }
        for (String mode : new String[]{"prefer", "require", "verify-ca", "allow"}) {
            assertInvalid(settings().put("sslMode", mode));
        }
    }

    @Test
    void rejectsConnectionOverridesAndInlineCredentialsWithoutEchoingSettings() {
        assertInvalid(settings().put("host", "127.0.0.1,other-host"));
        assertInvalid(settings().put("host", "127.0.0.1?sslmode=disable"));
        assertInvalid(settings().put("database", "state?sslmode=disable"));
        assertInvalid(settings().put("user", "user\nrole"));
        assertInvalid(settings().put("port", "5432"));
        assertInvalid(settings().put("port", 65536));
        assertInvalid(settings().put("sslMode", "disable").put("sslRootCert", "local-ca.pem"));
        assertInvalid(settings().put("secretRef", "inline-test-secret"));
        assertInvalid(settings().put("password", "inline-test-secret"));
        assertInvalid(settings().put("currentSchema", "public"));
    }

    private void assertInvalid(ObjectNode config) {
        var failure = assertThrows(InstallRejected.class, () -> FullPostgres.read(config, root));
        assertEquals("FULL_POSTGRES_CONFIG_INVALID", failure.code());
        assertFalse(failure.getMessage().contains("inline-test-secret"));
    }

    private static ObjectNode settings() {
        return new ObjectMapper().createObjectNode().put("host", "127.0.0.1").put("database", "full_config_test")
                .put("user", "full_user").put("secretRef", "file:absent-secret.txt");
    }
}
