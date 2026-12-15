package cn.agentplatform.bundle;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Arrays;

/** 部署侧信任状态和应用存储分离，升级或恢复应用状态不回滚信任。 */
public final class OfflineTrustStore {
    static final int MAX_LIST_BYTES = 2 * 1024 * 1024;
    private static final int SIGNATURE_BYTES = 64;
    private final Path directory;
    private final Path state;
    private final PublicKey trustedRoot;

    public OfflineTrustStore(Path directory, PublicKey trustedRoot) {
        this.directory = directory.toAbsolutePath().normalize();
        this.state = this.directory.resolve("release-trust.state");
        this.trustedRoot = trustedRoot;
    }

    public ReleaseTrust accept(byte[] canonicalList, byte[] signature, Instant trustedTime) throws IOException {
        if (canonicalList.length > MAX_LIST_BYTES) {
            throw new BundleRejectedException("TRUST_SCHEMA_INVALID", "Trust list is too large");
        }
        ReleaseTrust candidate = ReleaseTrust.read(canonicalList, signature, trustedRoot);
        Files.createDirectories(directory);
        // 校验上一版本和替换状态必须在同一把锁内，避免并发导入覆盖较新的信任。
        try (var channel = FileChannel.open(directory.resolve("release-trust.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                var lock = channel.lock()) {
            ReleaseTrust previous = Files.notExists(state, NOFOLLOW_LINKS) ? null : readState();
            candidate.checkUpdateFrom(previous, trustedTime);
            if (previous == null || previous.version() != candidate.version()) {
                writeState(canonicalList, signature);
            }
            return candidate;
        } catch (OverlappingFileLockException e) {
            throw new IOException("Release trust state is being updated", e);
        }
    }

    public ReleaseTrust current(Instant trustedTime) throws IOException {
        var current = readState();
        current.checkUpdateFrom(null, trustedTime);
        return current;
    }

    private ReleaseTrust readState() throws IOException {
        int max = SIGNATURE_BYTES + MAX_LIST_BYTES;
        byte[] saved;
        try (var input = Files.newInputStream(state, NOFOLLOW_LINKS)) {
            saved = input.readNBytes(max + 1);
        }
        if (saved.length <= SIGNATURE_BYTES || saved.length > max) {
            throw new BundleRejectedException("TRUST_STATE_INVALID", "Saved release trust is truncated or oversized");
        }
        // 状态文件同时保存分离签名和清单，复读仍从预置信任根验签。
        return ReleaseTrust.read(Arrays.copyOfRange(saved, SIGNATURE_BYTES, saved.length),
                Arrays.copyOf(saved, SIGNATURE_BYTES), trustedRoot);
    }

    private void writeState(byte[] list, byte[] signature) throws IOException {
        var pending = Files.createTempFile(directory, ".release-trust-", ".tmp");
        try {
            var bytes = ByteBuffer.allocate(SIGNATURE_BYTES + list.length).put(signature).put(list).flip();
            try (var output = FileChannel.open(pending, WRITE, NOFOLLOW_LINKS)) {
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            Files.move(pending, state, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
