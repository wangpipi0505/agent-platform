package cn.agentplatform.standalone;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/** Deployment-level authorization precedes resolving the host's case-sensitive user key. */
final class HostAccess {
    private static final Set<String> FIELDS = Set.of("exposure", "bindAddress", "port", "sharedKeyRef",
            "allowedClientIps", "trustedProxies", "fixedUserKey");
    private static final String USER_KEY = "X-User-Key";
    private static final String ACCESS_KEY = "X-Agent-Access-Key";
    private static final String FORWARDED_FOR = "X-Forwarded-For";

    private final InetSocketAddress listener;
    private final Set<InetAddress> allowed;
    private final Set<InetAddress> proxies;
    private final byte[] sharedKey;
    private final String fixedUserKey;

    private HostAccess(InetSocketAddress listener, Set<InetAddress> allowed, Set<InetAddress> proxies,
            byte[] sharedKey, String fixedUserKey) {
        this.listener = listener;
        this.allowed = allowed;
        this.proxies = proxies;
        this.sharedKey = sharedKey;
        this.fixedUserKey = fixedUserKey;
    }

    static HostAccess read(JsonNode config, Path directory) {
        if (!config.isMissingNode() && (!config.isObject()
                || config.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey())))) {
            throw invalid();
        }
        var address = literal(text(config, "bindAddress", "127.0.0.1"));
        var exposure = text(config, "exposure", "host-only");
        int port = config.path("port").asInt(18190);
        if (!Set.of("host-only", "external").contains(exposure) || (config.has("port")
                && (!config.path("port").isIntegralNumber() || !config.path("port").canConvertToInt()
                    || port < 1 || port > 65535))) {
            throw invalid();
        }
        var proxies = addressSet(config.path("trustedProxies"));
        var allowed = addressSet(config.path("allowedClientIps"));
        String keyRef = text(config, "sharedKeyRef", "");
        boolean publicListener = !(address.isLoopbackAddress() || address.isSiteLocalAddress() || privateIpv6(address));
        if ((publicListener || "external".equals(exposure)) && allowed.isEmpty() && keyRef.isEmpty()) {
            throw new InstallRejected("EXTERNAL_ACCESS_UNPROTECTED", "The deployed ingress requires service-level protection");
        }
        byte[] key = keyRef.isEmpty() ? null : LocalSecret.read(keyRef, directory, "HOST_SECRET_UNAVAILABLE")
                .getBytes(StandardCharsets.UTF_8);
        String fixed = text(config, "fixedUserKey", "");
        if (config.has("fixedUserKey") && !validUserKey(fixed)) throw invalid();
        return new HostAccess(new InetSocketAddress(address, port), allowed, proxies, key, fixed);
    }

    InetSocketAddress listener() {
        return listener;
    }

    boolean protectedChannel() {
        return sharedKey != null || !allowed.isEmpty();
    }

    String userKey(InetAddress peer, Headers headers) {
        InetAddress source = peer;
        if (!proxies.isEmpty()) {
            if (!proxies.contains(peer)) throw denied();
            String forwarded = single(headers, FORWARDED_FOR);
            try {
                source = literal(forwarded);
            } catch (InstallRejected malformed) {
                throw denied();
            }
        }
        if (!allowed.isEmpty() && !allowed.contains(source)) throw denied();
        if (sharedKey != null) {
            String supplied = single(headers, ACCESS_KEY);
            if (supplied == null || !MessageDigest.isEqual(sharedKey, supplied.getBytes(StandardCharsets.UTF_8))) {
                throw denied();
            }
        }
        String user = single(headers, USER_KEY);
        if (user == null && headers.containsKey(USER_KEY)) {
            throw new RequestRejected(400, "USER_KEY_INVALID", "Send a single X-User-Key");
        }
        if (user == null && !fixedUserKey.isEmpty()) return fixedUserKey;
        if (user == null || user.isBlank()) {
            throw new RequestRejected(400, "USER_KEY_REQUIRED", "The host must supply X-User-Key");
        }
        if (!validUserKey(user) || !fixedUserKey.isEmpty() && !fixedUserKey.equals(user)) {
            throw new RequestRejected(400, "USER_KEY_INVALID", "Invalid X-User-Key");
        }
        return user;
    }

    private static String single(Headers headers, String name) {
        var values = headers.get(name);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    private static boolean validUserKey(String user) {
        return user.length() >= 1 && user.length() <= 128
                && user.chars().allMatch(c -> c >= 33 && c <= 126 && c != ',');
    }

    private static Set<InetAddress> addressSet(JsonNode input) {
        if (input.isMissingNode()) return Set.of();
        if (!input.isArray()) throw invalid();
        var found = new HashSet<InetAddress>();
        for (JsonNode item : input) {
            if (!item.isTextual() || !found.add(literal(item.textValue()))) throw invalid();
        }
        return Set.copyOf(found);
    }

    private static boolean privateIpv6(InetAddress address) {
        byte[] bytes = address.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    private static InetAddress literal(String text) {
        if (text == null || !(text.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
                || text.indexOf(':') >= 0 && text.matches("[0-9a-fA-F:.]+"))) {
            throw invalid();
        }
        try {
            return InetAddress.getByName(text);
        } catch (UnknownHostException invalid) {
            throw invalid();
        }
    }

    private static String text(JsonNode node, String key, String fallback) {
        var value = node.path(key);
        if (value.isMissingNode()) return fallback;
        if (!value.isTextual() || value.textValue().isBlank()) throw invalid();
        return value.textValue();
    }

    private static RequestRejected denied() {
        return new RequestRejected(403, "HOST_ACCESS_DENIED", "Service-level host access denied");
    }

    private static InstallRejected invalid() {
        return new InstallRejected("HOST_ACCESS_CONFIG_INVALID", "Invalid runtime access settings");
    }
}
