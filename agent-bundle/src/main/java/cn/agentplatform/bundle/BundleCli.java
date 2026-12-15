package cn.agentplatform.bundle;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class BundleCli {
    private static final Set<String> TRUST_OPTIONS = Set.of("trust-root", "trust-state", "trust-list", "trust-signature");
    private static final Set<String> VERIFY_OPTIONS = Set.of("trust-root", "trust-state", "trust-list", "trust-signature",
            "bundle", "delivery-root", "profile", "runtime-version", "archive-sha256");

    private BundleCli() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err, Clock.systemUTC()));
    }

    static int run(String[] argv, PrintStream output, PrintStream errors, Clock clock) {
        try {
            if (argv.length < 2 || !"bundle".equals(argv[0])) throw usage();
            boolean verify = "verify".equals(argv[1]);
            if (!verify && !"trust-update".equals(argv[1])) throw usage();
            var options = options(argv, verify ? VERIFY_OPTIONS : TRUST_OPTIONS);
            Path archive = verify ? path(options, "bundle").toAbsolutePath().normalize() : null;
            Path rootFile = path(options, "trust-root");
            Path stateDirectory = path(options, "trust-state");
            boolean update = options.containsKey("trust-list");
            if (update != options.containsKey("trust-signature") || (!verify && !update)) throw usage();
            String expectedSha = options.get("archive-sha256");
            if (expectedSha != null && !expectedSha.matches("sha256:[0-9a-f]{64}")) throw usage();

            var root = ReleaseTrust.decode(new String(readSmall(rootFile, 512), UTF_8).strip());
            var state = new OfflineTrustStore(stateDirectory, root);
            var now = clock.instant();
            var trust = update ? state.accept(readSmall(path(options, "trust-list"), OfflineTrustStore.MAX_LIST_BYTES),
                    readSmall(path(options, "trust-signature"), 64), now) : state.current(now);
            var result = BundleJson.object().put("accepted", true).put("trustVersion", trust.version());
            if (verify) {
                Path delivery = options.containsKey("delivery-root") ? path(options, "delivery-root") : archive.getParent();
                var verified = BundleVerifier.verify(archive, delivery, trust, now, options.get("profile"),
                        options.getOrDefault("runtime-version", "1.0.0"), expectedSha);
                result.put("releaseId", verified.releaseId()).put("contentDigest", verified.contentDigest())
                        .put("archiveSha256", verified.archiveSha256()).put("profile", verified.profile());
            }
            output.println(new String(BundleJson.canonicalize(result), UTF_8));
            return 0;
        } catch (BundleRejectedException e) {
            reject(errors, e.code(), e.getMessage());
            return 1;
        } catch (IllegalArgumentException e) {
            reject(errors, "BUNDLE_CLI_USAGE", usage().getMessage());
            return 2;
        } catch (IOException e) {
            reject(errors, "BUNDLE_IO_FAILED", "Cannot read delivery materials or persist local trust state");
            return 3;
        }
    }

    private static Map<String, String> options(String[] argv, Set<String> allowed) {
        if (argv.length % 2 != 0) throw usage();
        Map<String, String> values = new HashMap<>();
        for (int i = 2; i < argv.length; i += 2) {
            if (!argv[i].startsWith("--") || !allowed.contains(argv[i].substring(2))
                    || argv[i + 1].isBlank() || argv[i + 1].startsWith("--")
                    || values.putIfAbsent(argv[i].substring(2), argv[i + 1]) != null) throw usage();
        }
        return values;
    }

    private static Path path(Map<String, String> options, String name) {
        if (!options.containsKey(name)) throw usage();
        return Path.of(options.get(name));
    }

    private static byte[] readSmall(Path path, int limit) throws IOException {
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new BundleRejectedException("BUNDLE_LIMIT_EXCEEDED", "Trust material is oversized");
            }
            return bytes;
        }
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Use bundle verify --bundle PATH --trust-root PATH --trust-state DIR "
                + "[--profile lite|full] [--runtime-version VERSION] [--delivery-root DIR] "
                + "[--archive-sha256 sha256:HEX] [--trust-list PATH --trust-signature PATH], "
                + "or bundle trust-update with trust-root, trust-state, trust-list and trust-signature");
    }

    private static void reject(PrintStream errors, String code, String message) {
        errors.println(new String(BundleJson.canonicalize(BundleJson.object().put("accepted", false)
                .put("code", code).put("message", message)), UTF_8));
    }
}
