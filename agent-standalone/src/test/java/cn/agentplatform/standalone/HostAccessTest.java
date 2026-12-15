package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostAccessTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path work;

    @Test
    void refusesAnUnprotectedExternalRouteEvenWhenTheBackendBindsLoopback() throws Exception {
        var error = assertThrows(InstallRejected.class, () ->
                HostAccess.read(JSON.readTree("{\"exposure\":\"external\",\"bindAddress\":\"127.0.0.1\"}"), work));
        assertEquals("EXTERNAL_ACCESS_UNPROTECTED", error.code());
    }

    @Test
    void checksTheServiceKeyBeforeResolvingHostIdentity() throws Exception {
        Files.writeString(work.resolve("service-key"), "local-test-secret");
        var guarded = HostAccess.read(JSON.readTree("""
                {"exposure":"external","sharedKeyRef":"file:service-key"}
                """), work);
        var headers = new Headers();
        var peer = InetAddress.getByName("127.0.0.1");
        assertEquals("HOST_ACCESS_DENIED", assertThrows(RequestRejected.class, () -> guarded.userKey(peer, headers)).code());

        headers.set("x-agent-access-key", "local-test-secret");
        assertEquals("USER_KEY_REQUIRED", assertThrows(RequestRejected.class, () -> guarded.userKey(peer, headers)).code());
        headers.set("x-user-key", "Scope:Alice");
        assertEquals("Scope:Alice", guarded.userKey(peer, headers));
        headers.add("X-User-Key", "Scope:Bob");
        assertEquals("USER_KEY_INVALID", assertThrows(RequestRejected.class, () -> guarded.userKey(peer, headers)).code());
    }

    @Test
    void acceptsForwardedSourceOnlyFromAnExplicitTrustedPeer() throws Exception {
        var config = JSON.readTree("""
                {"exposure":"external","trustedProxies":["127.0.0.1"],"allowedClientIps":["192.0.2.10"]}
                """);
        var guarded = HostAccess.read(config, work);
        var headers = new Headers();
        headers.set("X-User-Key", "Alice");
        headers.set("X-Forwarded-For", "192.0.2.10");
        assertEquals("Alice", guarded.userKey(InetAddress.getByName("127.0.0.1"), headers));
        var denied = assertThrows(RequestRejected.class, () -> guarded.userKey(InetAddress.getByName("127.0.0.2"), headers));
        assertEquals("HOST_ACCESS_DENIED", denied.code());
        headers.set("X-Forwarded-For", "192.0.2.10, 192.0.2.11");
        var proxy = InetAddress.getByName("127.0.0.1");
        assertEquals("HOST_ACCESS_DENIED", assertThrows(RequestRejected.class, () -> guarded.userKey(proxy, headers)).code());
    }

    @Test
    void fixedModeBindsASingleCaseSensitiveIdentity() throws Exception {
        var guarded = HostAccess.read(JSON.readTree("{\"fixedUserKey\":\"Alice\"}"), work);
        var headers = new Headers();
        var peer = InetAddress.getByName("127.0.0.1");
        assertEquals("Alice", guarded.userKey(peer, headers));
        headers.set("X-User-Key", "alice");
        assertEquals("USER_KEY_INVALID", assertThrows(RequestRejected.class, () -> guarded.userKey(peer, headers)).code());
    }
}
