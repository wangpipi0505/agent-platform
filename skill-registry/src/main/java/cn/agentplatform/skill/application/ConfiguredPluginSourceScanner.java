package cn.agentplatform.skill.application;

import cn.agentplatform.common.Actor;
import cn.agentplatform.common.Json;
import cn.agentplatform.common.PlatformException;
import cn.agentplatform.common.SecretVault;
import cn.agentplatform.common.authority.CurrentAuthorityClient;
import cn.agentplatform.common.authority.PluginResourceRoutes;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

/** Reads only approved source data. Each scanner returns a complete, validated snapshot. */
@Component
final class ConfiguredPluginSourceScanner implements PluginSourceScanner {
    private static final int MAX_CATALOG_BYTES = 2 * 1024 * 1024;
    private static final int IO_SECONDS = 10;
    private final String directoryRoot;
    private final String gitRoot;
    private final JsonNode registryEndpoints;
    private final String appOrigin;
    private final ObjectProvider<CurrentAuthorityClient> authority;
    private final PluginCapabilityResolver capabilities;
    private final HttpClient http;

    @Autowired
    ConfiguredPluginSourceScanner(
            @Value("${agent.plugins.directory-root:}") String directoryRoot,
            @Value("${agent.plugins.git-root:}") String gitRoot,
            @Value("${agent.plugins.registry-endpoints:}") String registryEndpoints,
            @Value("${agent.services.app:http://127.0.0.1:18081}") String appOrigin,
            ObjectProvider<CurrentAuthorityClient> authority,
            PluginCapabilityResolver capabilities) {
        this(directoryRoot, gitRoot, registryEndpoints, appOrigin, authority, capabilities,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    ConfiguredPluginSourceScanner(String directoryRoot, String gitRoot, String registryEndpoints,
                                  String appOrigin, ObjectProvider<CurrentAuthorityClient> authority,
                                  PluginCapabilityResolver capabilities, HttpClient http) {
        this.directoryRoot = directoryRoot;
        this.gitRoot = gitRoot;
        this.registryEndpoints = Json.read(registryEndpoints.isBlank() ? "{}" : registryEndpoints);
        this.appOrigin = appOrigin;
        this.authority = authority;
        this.capabilities = capabilities;
        this.http = http;
    }

    @Override
    public List<DiscoveredPlugin> scan(
            String tenant, long sourceId, String type, String location, long batchNo) {
        return scan(tenant, sourceId, type, location, batchNo, null);
    }

    @Override
    public List<DiscoveredPlugin> scan(
            String tenant, long sourceId, String type, String location, long batchNo, String secretRef) {
        try {
            return switch (type) {
                case "DIRECTORY" -> parse(tenant, directory(tenant, location));
                case "GIT" -> parse(tenant, git(tenant, location));
                case "REGISTRY" -> parse(tenant, registry(tenant, location, secretRef));
                case "CAPABILITY_PACKAGE" -> List.of(capabilityPackage(tenant, location));
                default -> throw failure("插件来源类型无效");
            };
        } catch (PlatformException failure) {
            if ("PLUGIN_SOURCE_READ_FAILED".equals(failure.code())) throw failure;
            throw failure("无法读取插件来源或核验能力引用");
        } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
            throw failure("无法读取插件来源或解析完整清单");
        }
    }

    private byte[] directory(String tenant, String location) throws IOException {
        Path directory = approvedPath(directoryRoot, tenant, location);
        Path manifest = directory.resolve("plugins.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS))
            throw failure("批准目录缺少常规文件 plugins.json");
        return readBounded(Files.newInputStream(manifest, LinkOption.NOFOLLOW_LINKS));
    }

    private static Path approvedPath(String setting, String tenant, String location) throws IOException {
        if (setting.isBlank() || !tenant.matches("[A-Za-z0-9_-]{1,128}"))
            throw failure("未配置该租户的批准来源根目录");
        Path deploymentRoot = Path.of(setting).toRealPath();
        Path tenantRoot = deploymentRoot.resolve(tenant);
        if (Files.isSymbolicLink(tenantRoot)) throw failure("来源根目录不能是符号链接");
        tenantRoot = tenantRoot.toRealPath();
        Path requested = location.startsWith("file:") ? Path.of(URI.create(location))
                : tenantRoot.resolve(location);
        Path real = requested.toRealPath();
        if (!tenantRoot.startsWith(deploymentRoot) || !real.startsWith(tenantRoot) || !Files.isDirectory(real))
            throw failure("插件来源不在部署批准的租户目录内");
        return real;
    }

    private byte[] git(String tenant, String location) throws IOException {
        int split = location.lastIndexOf('#');
        if (split < 1 || !location.substring(split + 1).matches("[a-f0-9]{40}|[a-f0-9]{64}"))
            throw failure("Git 来源须指定固定完整提交摘要");
        Path repository = approvedPath(gitRoot, tenant, location.substring(0, split));
        if (!Files.isDirectory(repository.resolve(".git"), LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(repository.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS))
            throw failure("批准路径不是独立 Git 仓库");
        String commit = location.substring(split + 1);
        if (!"commit".equals(new String(gitObject(repository, "-t", commit), StandardCharsets.UTF_8).trim()))
            throw failure("Git 来源引用必须是提交对象");
        return gitObject(repository, "blob", commit + ":plugins.json");
    }

    private static byte[] gitObject(Path repository, String operation, String object) throws IOException {
        // The exact canonical repository was approved by the tenant root check. A read-only mount
        // may have a different owner than the service account, so trust only this Git path.
        var command = new ProcessBuilder("git", "--no-replace-objects", "-c", "safe.directory=" + repository,
                "-C", repository.toString(),
                "cat-file", operation, object).redirectError(ProcessBuilder.Redirect.DISCARD);
        command.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        command.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        command.environment().put("GIT_CONFIG_GLOBAL", System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null");
        command.environment().put("GIT_TERMINAL_PROMPT", "0");
        command.environment().put("GIT_NO_LAZY_FETCH", "1");
        Process process = command.start();
        try {
            return withinDeadline(() -> {
                byte[] document = readBounded(process.getInputStream());
                if (process.waitFor() != 0) throw failure("固定 Git 提交缺少可读的 plugins.json");
                return document;
            });
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private byte[] registry(String tenant, String location, String secretRef) {
        URI uri = URI.create(location);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null || uri.getRawQuery() != null)
            throw failure("Registry 必须使用不携带凭据的 HTTPS 清单地址");
        boolean approved = false;
        JsonNode endpoints = registryEndpoints.path(tenant);
        if (endpoints.isArray()) {
            for (JsonNode candidate : endpoints) approved |= location.equals(candidate.asText());
        }
        if (!approved) throw failure("Registry 清单端点未获租户部署批准");
        String token = secretRef == null ? null : SecretVault.resolve(secretRef,
                new Actor(tenant, PluginDiscoveryExecutor.SYSTEM_PRINCIPAL, Set.of(), Map.of()));
        return readHttp(uri, token);
    }

    private DiscoveredPlugin capabilityPackage(String tenant, String location) throws IOException {
        int split = location.lastIndexOf('@');
        if (split < 1 || !location.substring(0, split).matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                || !location.substring(split + 1).matches("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,63}"))
            throw failure("能力包来源须指定 packageId@packageVersion");
        String packageId = location.substring(0, split);
        String version = location.substring(split + 1);
        CurrentAuthorityClient client = authority.getIfAvailable();
        if (client == null) throw failure("固定能力包读取授权未就绪");
        String ticket = client.client(PluginResourceRoutes.packageSource(tenant, packageId, version)).value();
        URI uri = UriComponentsBuilder.fromUriString(appOrigin).path(PluginResourceRoutes.PACKAGE_SOURCE)
                .queryParam("version", "{version}").queryParam("tenant", "{tenant}")
                .encode().buildAndExpand(packageId, version, tenant).toUri();
        var envelope = readJson(readHttp(uri, ticket));
        var data = envelope.path("data");
        if (!"OK".equals(envelope.path("code").asText()) || !packageId.equals(data.path("packageId").asText())
                || !version.equals(data.path("version").asText())
                || !data.path("sha256").asText().matches("[a-f0-9]{64}")
                || !data.path("bindings").isArray() || data.path("bindings").isEmpty())
            throw failure("固定能力包缺少完整的已登记技能绑定");
        var entries = new ArrayList<Map<String, Object>>();
        for (JsonNode binding : data.path("bindings")) {
            String ref = binding.path("skillCode").asText() + "@" + binding.path("version").asText();
            String digest = binding.path("sha256").asText();
            capabilities.resolve(tenant, "SKILL", ref, digest, false);
            entries.add(Map.of("type", "SKILL", "ref", ref, "digest", digest));
        }
        String name = data.path("name").asText(packageId);
        Map<String, Object> manifest = Map.of("code", packageId, "version", version, "name", name,
                "packageDigest", data.path("sha256").asText(), "capabilities", entries);
        return new DiscoveredPlugin(packageId, name, version, manifest, List.copyOf(entries));
    }

    private byte[] readHttp(URI uri, String bearer) {
        var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(IO_SECONDS))
                .header("Accept", "application/json").GET();
        if (bearer != null) builder.header("Authorization", "Bearer " + bearer);
        return withinDeadline(() -> {
            HttpResponse<InputStream> result = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (result.statusCode() != 200) {
                result.body().close();
                throw failure("批准来源拒绝请求或未提供完整清单");
            }
            return readBounded(result.body());
        });
    }

    private List<DiscoveredPlugin> parse(String tenant, byte[] content) throws IOException {
        JsonNode plugins = readJson(content).path("plugins");
        if (!plugins.isArray()) throw failure("清单须含 plugins 数组");
        var discovered = new ArrayList<DiscoveredPlugin>();
        for (JsonNode plugin : plugins) {
            String code = text(plugin, "code", 64);
            String name = text(plugin, "name", 128);
            String version = text(plugin, "version", 64);
            if (!code.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || !plugin.path("capabilities").isArray())
                throw failure("插件编码或能力数组无效");
            var declared = new ArrayList<Map<String, Object>>();
            var seen = new HashSet<String>();
            for (JsonNode entry : plugin.path("capabilities")) {
                String type = text(entry, "type", 24);
                String ref = text(entry, "ref", 256);
                String digest = text(entry, "digest", 64);
                if (!seen.add(type + ":" + ref)) throw failure("插件清单重复声明能力");
                capabilities.resolve(tenant, type, ref, digest, false);
                declared.add(Map.of("type", type, "ref", ref, "digest", digest));
            }
            if (Json.canonical(plugin).getBytes(StandardCharsets.UTF_8).length > 256 * 1024)
                throw failure("单项插件清单超过规定大小");
            @SuppressWarnings("unchecked")
            Map<String, Object> manifest = Json.read(plugin.toString(), Map.class);
            discovered.add(new DiscoveredPlugin(code, name, version, manifest, List.copyOf(declared)));
        }
        return List.copyOf(discovered);
    }

    private static JsonNode readJson(byte[] content) throws IOException {
        var node = Json.mapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(content);
        if (node == null || !node.isObject()) throw failure("插件来源没有返回完整 JSON 对象");
        return node;
    }

    private static String text(JsonNode node, String key, int max) {
        JsonNode value = node.path(key);
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > max)
            throw failure("插件清单缺少有效的 " + key);
        return value.textValue();
    }

    private static byte[] readBounded(InputStream source) throws IOException {
        try (source) {
            byte[] content = source.readNBytes(MAX_CATALOG_BYTES + 1);
            if (content.length > MAX_CATALOG_BYTES) throw failure("插件清单超过允许大小");
            return content;
        }
    }

    private static byte[] withinDeadline(java.util.concurrent.Callable<byte[]> read) {
        var task = new FutureTask<>(read);
        Thread.startVirtualThread(task);
        try {
            return task.get(IO_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure("插件来源读取已取消");
        } catch (TimeoutException timeout) {
            throw failure("插件来源读取超时");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof PlatformException safe) throw safe;
            throw failure("插件来源读取失败");
        } finally {
            task.cancel(true);
        }
    }

    static PlatformException failure(String message) {
        return new PlatformException(422, "PLUGIN_SOURCE_READ_FAILED", message);
    }
}
