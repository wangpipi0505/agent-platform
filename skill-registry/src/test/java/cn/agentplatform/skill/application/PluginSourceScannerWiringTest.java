package cn.agentplatform.skill.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import cn.agentplatform.common.PlatformException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.jdbc.core.JdbcTemplate;

class PluginSourceScannerWiringTest {

    @TempDir Path root;

    @Test
    void discoveredPluginComesFromConfiguredDirectory() throws Exception {
        Path approvedRoot = Files.createDirectory(root.resolve("approved"));
        Path source = Files.createDirectories(approvedRoot.resolve("fixture-tenant/directory-source"));
        Files.writeString(source.resolve("plugins.json"), """
                {"plugins":[{"code":"directory-fact","name":"Directory fact",
                "version":"2.4.1","capabilities":[]}]}
                """);

        try (var context = scannerBeans(approvedRoot)) {
            List<DiscoveredPlugin> result = context.getBean(PluginSourceScanner.class)
                    .scan("fixture-tenant", 7, "DIRECTORY", source.toUri().toString(), 1);

            assertEquals(List.of("directory-fact@2.4.1"), result.stream()
                    .map(plugin -> plugin.code() + "@" + plugin.version()).toList());
        }
    }

    @Test
    void directoryLocationsOutsideApprovedRootAreRejected() throws Exception {
        Path approvedRoot = Files.createDirectory(root.resolve("approved"));
        Files.createDirectory(approvedRoot.resolve("fixture-tenant"));
        Path source = Files.createDirectory(root.resolve("unapproved"));
        Files.writeString(source.resolve("plugins.json"), "{\"plugins\":[]}");

        try (var context = scannerBeans(approvedRoot)) {
            var scanner = context.getBean(PluginSourceScanner.class);
            var error = assertThrows(PlatformException.class,
                    () -> scanner.scan("fixture-tenant", 8, "DIRECTORY", source.toUri().toString(), 1));
            assertEquals("PLUGIN_SOURCE_READ_FAILED", error.code());
        }
    }

    @Test
    void malformedDirectoryManifestFailsInsteadOfPublishingEmptyCatalog() throws Exception {
        Path approvedRoot = Files.createDirectory(root.resolve("approved"));
        Path source = Files.createDirectories(approvedRoot.resolve("fixture-tenant/directory-source"));
        Files.writeString(source.resolve("plugins.json"), "{\"plugins\":[");

        try (var context = scannerBeans(approvedRoot)) {
            var scanner = context.getBean(PluginSourceScanner.class);
            var error = assertThrows(PlatformException.class,
                    () -> scanner.scan("fixture-tenant", 9, "DIRECTORY", source.toUri().toString(), 1));
            assertEquals("PLUGIN_SOURCE_READ_FAILED", error.code());
        }
    }

    @Test
    void gitUsesPinnedCommitInsteadOfCurrentWorkingTree() throws Exception {
        Path approvedRoot = Files.createDirectory(root.resolve("approved"));
        Path repository = Files.createDirectories(approvedRoot.resolve("fixture-tenant/repository"));
        git(repository, "init", "--quiet");
        Path manifest = repository.resolve("plugins.json");
        Files.writeString(manifest, """
                {"plugins":[{"code":"pinned-git","name":"Git fixture","version":"3","capabilities":[]}]}
                """);
        git(repository, "add", "plugins.json");
        git(repository, "-c", "user.name=R57 Fixture", "-c", "user.email=fixture@example.invalid",
                "-c", "commit.gpgsign=false", "commit", "--quiet", "-m", "Pinned plugin manifest");
        String commit = git(repository, "rev-parse", "HEAD");
        Files.writeString(manifest, "{\"plugins\":[]}");

        try (var context = scannerBeans(approvedRoot)) {
            var scanner = context.getBean(PluginSourceScanner.class);
            var records = scanner.scan("fixture-tenant", 10, "GIT", repository.toUri() + "#" + commit, 1);
            assertEquals(List.of("pinned-git"), records.stream().map(DiscoveredPlugin::code).toList());
            var error = assertThrows(PlatformException.class,
                    () -> scanner.scan("fixture-tenant", 10, "GIT", repository.toUri() + "#HEAD", 1));
            assertEquals("PLUGIN_SOURCE_READ_FAILED", error.code());
        }
    }

    private static String git(Path repository, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String text;
        try (var stdout = process.getInputStream()) {
            text = new String(stdout.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
        }
        assertEquals(0, process.waitFor(), text);
        return text;
    }

    private static AnnotationConfigApplicationContext scannerBeans(Path approvedRoot) {
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class));
        context.register(PluginCapabilityResolver.class);
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                "plugin-scanner-test", Map.of("agent.plugins.directory-root", approvedRoot.toString(),
                        "agent.plugins.git-root", approvedRoot.toString())));
        var components = new ClassPathBeanDefinitionScanner(context, false);
        components.addIncludeFilter(new AssignableTypeFilter(PluginSourceScanner.class));
        components.addExcludeFilter((metadata, factory) -> metadata.getClassMetadata().hasEnclosingClass());
        components.scan("cn.agentplatform.skill.application");
        context.refresh();
        return context;
    }
}
