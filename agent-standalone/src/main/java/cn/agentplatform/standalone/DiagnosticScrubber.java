package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class DiagnosticScrubber {
    private static final int MAX_DEPTH = 32;
    private static final Set<String> CREDENTIAL_NAMES = Set.of("authorization", "proxyauthorization", "cookie",
            "setcookie", "credential", "credentials", "password", "passwd", "pwd", "passphrase", "apikey", "token",
            "privatekey", "secret", "secretkey", "clientsecret", "connectionstring", "tokenvalue", "keyvalue");
    private static final Set<String> REFERENCE_NAMES = Set.of("secretref", "authref", "sharedkeyref", "apikeyref",
            "tokenref", "passwordref", "credentialref", "privatekeyref", "clientsecretref");
    private static final Pattern CREDENTIAL_TEXT = Pattern.compile("""
            (?ix)
              \\b(?:bearer|basic)\\s+[a-z0-9+/=_\\-.]{4,}
            | \\b(?:authorization|proxy[-_ ]?authorization|cookie|set[-_ ]?cookie|(?:x[-_ ])?api[-_ ]?key
              |access[-_ ]?token|refresh[-_ ]?token|auth[-_ ]?token|client[-_ ]?secret|private[-_ ]?key
              |password|passwd|pwd|passphrase|secret(?:[-_ ]?key)?|token|credential)\\s*["']?\\s*[:=]\\s*\\S
            | \\b[a-z][a-z0-9+.\\-]*://[^/\\s?\\#]*@
            | -----BEGIN[^\\r\\n]*PRIVATE\\x20KEY-----
            | \\beyJ[a-z0-9_-]{8,}\\.[a-z0-9_-]{8,}\\.[a-z0-9_-]{8,}
            | \\b(?:sk[-_][a-z0-9_-]{12,}|gh[pousr]_[a-z0-9_]{8,}|AKIA[A-Z0-9]{16})
            """);
    private final List<String> literals;

    DiagnosticScrubber(Collection<String> credentials) {
        var candidates = new LinkedHashSet<String>();
        for (String value : credentials) {
            if (value == null || value.isBlank()) continue;
            candidates.add(value);
            candidates.add(URLEncoder.encode(value, UTF_8));
            if (value.length() >= 4) {
                byte[] bytes = value.getBytes(UTF_8);
                candidates.add(Base64.getEncoder().encodeToString(bytes));
                candidates.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
            }
        }
        this.literals = List.copyOf(candidates);
    }

    static DiagnosticScrubber forConfig(JsonNode config, Path directory, boolean exportingBody) {
        var references = new LinkedHashSet<String>();
        references(config, references, 0);
        var values = new ArrayList<String>();
        for (String ref : references) {
            try {
                values.add(LocalSecret.read(ref, directory, "DIAGNOSTIC_CREDENTIAL_SCOPE_UNAVAILABLE"));
            } catch (InstallRejected unavailable) {
                if (exportingBody) throw unavailable;
            }
        }
        return new DiagnosticScrubber(values);
    }

    private static void references(JsonNode node, Set<String> found, int depth) {
        if (depth > MAX_DEPTH || node == null) return;
        if (node.isObject()) {
            for (var field : node.properties()) {
                var value = field.getValue();
                String name = normalizedName(field.getKey());
                if (REFERENCE_NAMES.contains(name) && value.isTextual() && LocalSecret.reference(value.textValue())) {
                    found.add(value.textValue());
                } else {
                    references(value, found, depth + 1);
                }
            }
        } else if (node.isArray()) {
            for (var child : node) references(child, found, depth + 1);
        }
    }

    JsonNode clean(JsonNode node, String path, JsonNode frozen) {
        return copy(node, path, frozen, 0);
    }

    private JsonNode copy(JsonNode value, String path, JsonNode frozen, int depth) {
        if (value == null || depth > MAX_DEPTH || DiagnosticPolicy.markedCredential(frozen, path)) return null;
        if (value.isObject()) {
            var result = DiagnosticPolicy.JSON.createObjectNode();
            for (var entry : value.properties()) {
                String key = entry.getKey();
                if (credentialName(key) || containsCredential(key)) continue;
                JsonNode approved = copy(entry.getValue(), path + "." + key, frozen, depth + 1);
                if (approved != null) result.set(key, approved);
            }
            return result;
        }
        if (value.isArray()) {
            var result = DiagnosticPolicy.JSON.createArrayNode();
            for (var child : value) {
                JsonNode approved = copy(child, path, frozen, depth + 1);
                if (approved != null) result.add(approved);
            }
            return result;
        }
        if (value.isTextual()) return cleanText(value.textValue(), path, frozen, depth);
        return containsCredential(value.asText()) ? null : value;
    }

    private JsonNode cleanText(String value, String path, JsonNode frozen, int depth) {
        String trimmed = value.strip();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                JsonNode inner = DiagnosticPolicy.JSON.readTree(trimmed);
                JsonNode approved = copy(inner, path, frozen, depth + 1);
                return approved == null ? null : TextNode.valueOf(DiagnosticPolicy.JSON.writeValueAsString(approved));
            } catch (JsonProcessingException malformed) {
                return null;
            }
        }
        // A suspected credential in prose is ambiguous. Omit the entire fragment before constructing the archive.
        return containsCredential(value) ? null : TextNode.valueOf(value);
    }

    void verify(JsonNode node) {
        if (node.isObject()) {
            for (var field : node.properties()) {
                if (credentialName(field.getKey()) || containsCredential(field.getKey())) throw unsafe();
                verify(field.getValue());
            }
        } else if (node.isArray()) {
            for (var element : node) verify(element);
        } else if (containsCredential(node.asText())) {
            throw unsafe();
        }
    }

    void verifyText(String value) {
        if (containsCredential(value)) throw unsafe();
    }

    private boolean containsCredential(String text) {
        if (text == null || text.isEmpty()) return false;
        String decoded = text;
        for (int encodingLayer = 0; encodingLayer < 3; encodingLayer++) {
            String normalized = Normalizer.normalize(decoded, Normalizer.Form.NFKC);
            if (CREDENTIAL_TEXT.matcher(normalized).find()) return true;
            for (String literal : literals) {
                if (decoded.contains(literal) || normalized.contains(literal)) return true;
            }
            if (decoded.indexOf('%') < 0) break;
            try {
                String next = URLDecoder.decode(decoded.replace("+", "%2B"), UTF_8);
                if (next.equals(decoded)) break;
                decoded = next;
            } catch (IllegalArgumentException malformedEscape) {
                break;
            }
        }
        return false;
    }

    private static boolean credentialName(String name) {
        String normalized = normalizedName(name);
        return CREDENTIAL_NAMES.contains(normalized) || normalized.endsWith("password")
                || normalized.endsWith("passwd") || normalized.endsWith("apikey")
                || normalized.endsWith("authorization") || normalized.endsWith("cookie")
                || normalized.endsWith("secret") || normalized.endsWith("token")
                || normalized.endsWith("privatekey");
    }

    private static String normalizedName(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static InstallRejected unsafe() {
        return new InstallRejected("DIAGNOSTIC_CREDENTIAL_DETECTED", "A possible credential remained in diagnostic export materials");
    }
}
