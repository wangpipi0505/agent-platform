package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import cn.agentplatform.bundle.BundleModels;
import cn.agentplatform.bundle.BundleRejectedException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

final class RuntimeModels {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SUPPORTED_CAPABILITIES = Set.of("chat", "tools", "json");

    record Connection(String id, String displayName, String protocol, URI endpoint, String modelName,
                      String secretRef, boolean enabled, Set<String> capabilities, long contextWindow, String checkedDigest) {}
    record Selection(String defaultConnectionId, Map<String, Connection> connections, List<String> fallbacks) {}
    record Choice(String id, String displayName, boolean selected) {}
    record ActiveModel(String id, String digest, OpenAiModel client) {}

    private final Path config;
    private final BundleModels requirements;
    private final Clock clock;

    RuntimeModels(Path config, BundleModels requirements, Clock clock) {
        this.config = config.toAbsolutePath().normalize();
        this.requirements = requirements;
        this.clock = clock;
    }

    List<Choice> list() throws IOException {
        return choices(read(InstallConfiguration.parse(InstallConfiguration.configurationBytes(config)).path("models")));
    }

    List<Choice> apply(Path proposedSettings) throws IOException {
        byte[] original = InstallConfiguration.configurationBytes(config);
        ObjectNode root = InstallConfiguration.parse(original);
        ObjectNode settings = InstallConfiguration.parse(InstallConfiguration.configurationBytes(proposedSettings));
        Selection proposal = read(settings);
        Connection selected = requireDefault(proposal);
        requirements.checkConnection(selected.capabilities(), selected.contextWindow());
        validateFallbacks(root, proposal);
        for (JsonNode item : settings.path("connections")) {
            ObjectNode row = (ObjectNode) item;
            Connection connection = proposal.connections().get(row.path("id").textValue());
            row.remove(List.of("checkedDigest", "checkedAt"));
            if (connection.enabled()) {
                new OpenAiModel(connection, config.getParent()).probe();
                row.put("checkedDigest", digest(connection));
                row.put("checkedAt", clock.instant().toString());
            }
        }
        root.set("models", settings);
        save(original, InstallConfiguration.write(root));
        return choices(read(settings));
    }

    void check() throws IOException {
        active().client().probe();
    }

    ActiveModel active() throws IOException {
        Selection settings = read(InstallConfiguration.parse(InstallConfiguration.configurationBytes(config)).path("models"));
        return checked(requireDefault(settings));
    }

    FullModelRoute routing() throws IOException {
        var root = InstallConfiguration.parse(InstallConfiguration.configurationBytes(config));
        var selected = read(root.path("models"));
        var route = new ArrayList<ActiveModel>();
        route.add(checked(requireDefault(selected)));
        for (var fallback : validateFallbacks(root, selected)) {
            route.add(checked(fallback));
        }
        return new FullModelRoute(route);
    }

    private List<Connection> validateFallbacks(JsonNode root, Selection selection) {
        if (!selection.fallbacks().isEmpty() && !"full".equals(root.path("profile").asText())) {
            throw new InstallRejected("MODEL_ROUTE_PROFILE_UNSUPPORTED", "Automatic model fallback requires the full profile");
        }
        var used = new LinkedHashSet<String>();
        used.add(selection.defaultConnectionId());
        var result = new ArrayList<Connection>();
        for (String id : selection.fallbacks()) {
            var connection = selection.connections().get(id);
            if (!used.add(id) || connection == null || !connection.enabled()) throw invalidRoute();
            requirements.checkConnection(connection.capabilities(), connection.contextWindow());
            result.add(connection);
        }
        return result;
    }

    private ActiveModel checked(Connection selected) throws IOException {
        if (!digest(selected).equals(selected.checkedDigest())) {
            throw new InstallRejected("MODEL_CONNECTION_NOT_CHECKED", "Verify and save the selected connection first");
        }
        requirements.checkConnection(selected.capabilities(), selected.contextWindow());
        return new ActiveModel(selected.id(), selected.checkedDigest(), new OpenAiModel(selected, config.getParent()));
    }

    private List<Choice> choices(Selection selection) throws IOException {
        var visible = new java.util.ArrayList<Choice>();
        for (Connection connection : selection.connections().values()) {
            if (connection.enabled() && digest(connection).equals(connection.checkedDigest()) && compatible(connection)) {
                visible.add(new Choice(connection.id(), connection.displayName(),
                        connection.id().equals(selection.defaultConnectionId())));
            }
        }
        return List.copyOf(visible);
    }

    private boolean compatible(Connection connection) {
        try {
            requirements.checkConnection(connection.capabilities(), connection.contextWindow());
            return true;
        } catch (BundleRejectedException incompatible) {
            return false;
        }
    }

    private static Connection requireDefault(Selection selection) {
        var connection = selection.connections().get(selection.defaultConnectionId());
        if (connection == null || !connection.enabled()) {
            throw new InstallRejected("MODEL_DEFAULT_REQUIRED", "Select an enabled default model connection");
        }
        return connection;
    }

    private static Selection read(JsonNode settings) {
        if (settings.isMissingNode()) return new Selection("", Map.of(), List.of());
        JsonNode rows = settings.path("connections");
        if (!settings.isObject() || !rows.isArray()) throw invalid();
        String defaultId = settings.path("defaultConnectionId").asText("");
        Map<String, Connection> connections = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            String id = string(row, "id", 64);
            String protocol = string(row, "protocol", 64);
            JsonNode rawCapabilities = row.path("capabilities");
            var capabilities = new TreeSet<String>();
            if (!row.isObject() || !id.matches("[A-Za-z][A-Za-z0-9_.-]{0,63}") || !rawCapabilities.isArray()
                    || !"OPENAI_COMPATIBLE".equals(protocol) || !row.path("enabled").isBoolean()) {
                throw invalid();
            }
            for (JsonNode capability : rawCapabilities) {
                if (!capability.isTextual() || !SUPPORTED_CAPABILITIES.contains(capability.textValue())
                        || !capabilities.add(capability.textValue())) {
                    throw invalid();
                }
            }
            var context = row.path("contextWindow");
            if (!capabilities.contains("chat") || (!context.isMissingNode()
                    && (!context.isIntegralNumber() || !context.canConvertToLong() || context.longValue() < 1))) {
                throw invalid();
            }
            String secretRef = row.path("secretRef").asText("");
            if (row.has("secretRef") && (!row.path("secretRef").isTextual() || !(secretRef.isEmpty()
                    || LocalSecret.reference(secretRef)))) {
                throw invalid();
            }
            var connection = new Connection(id, string(row, "displayName", 128), protocol,
                    endpoint(string(row, "endpoint", 2048)), string(row, "modelName", 256),
                    secretRef, row.path("enabled").booleanValue(), Set.copyOf(capabilities),
                    context.asLong(0), row.path("checkedDigest").asText(""));
            if (connections.putIfAbsent(id, connection) != null) throw invalid();
        }
        var fallbacks = new ArrayList<String>();
        var configured = settings.path("fallbackConnectionIds");
        if (!configured.isMissingNode() && (!configured.isArray() || configured.size() > 3)) throw invalidRoute();
        for (var id : configured) {
            if (!id.isTextual() || !id.textValue().matches("[A-Za-z][A-Za-z0-9_.-]{0,63}")) throw invalidRoute();
            fallbacks.add(id.textValue());
        }
        return new Selection(defaultId, Collections.unmodifiableMap(connections), List.copyOf(fallbacks));
    }

    private static InstallRejected invalidRoute() {
        return new InstallRejected("MODEL_ROUTE_INVALID", "The full model fallback order must use distinct, enabled connections");
    }

    private static URI endpoint(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!Set.of("http", "https").contains(scheme) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || uri.getPort() > 65535) {
                throw invalid();
            }
            return uri;
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
    }

    private static String digest(Connection connection) throws IOException {
        var source = List.of(connection.id(), connection.displayName(), connection.protocol(), connection.endpoint().toString(),
                connection.modelName(), connection.secretRef(), connection.enabled(), new TreeSet<>(connection.capabilities()),
                connection.contextWindow());
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(source)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Java runtime lacks SHA-256", impossible);
        }
    }

    private void save(byte[] original, byte[] updated) throws IOException {
        Path lockPath = config.resolveSibling(config.getFileName() + ".models.lock");
        try (var channel = FileChannel.open(lockPath, CREATE, WRITE, NOFOLLOW_LINKS); var lock = channel.tryLock()) {
            if (lock == null || !Arrays.equals(original, InstallConfiguration.configurationBytes(config))) {
                throw new InstallRejected("RUNTIME_CONFIG_CHANGED", "Configuration changed during model verification");
            }
            var stage = Files.createTempFile(config.getParent(), ".models-", ".yaml");
            try {
                try (var writer = FileChannel.open(stage, WRITE, NOFOLLOW_LINKS)) {
                    ByteBuffer bytes = ByteBuffer.wrap(updated);
                    while (bytes.hasRemaining()) writer.write(bytes);
                    writer.force(true);
                }
                Files.move(stage, config, ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(stage);
            }
        } catch (OverlappingFileLockException busy) {
            throw new InstallRejected("RUNTIME_CONFIG_CHANGED", "Another administrator is updating the configuration");
        }
    }

    private static String string(JsonNode row, String key, int limit) {
        var candidate = row.path(key);
        if (!candidate.isTextual() || candidate.textValue().isBlank() || candidate.textValue().length() > limit) throw invalid();
        return candidate.textValue();
    }

    private static InstallRejected invalid() {
        return new InstallRejected("MODEL_SETTINGS_INVALID", "A model connection has invalid or duplicated settings");
    }
}
