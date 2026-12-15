package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import org.sqlite.SQLiteConnection;

final class SqliteBackup {
    record Receipt(String sha256, long bytes) {}

    private SqliteBackup() {}

    static Receipt copy(Path source, Path output) throws IOException, SQLException {
        var destination = output.toAbsolutePath().normalize();
        var parent = destination.getParent();
        Files.createDirectories(parent);
        try (var channel = FileChannel.open(parent.resolve(".runtime-backup.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                var lock = channel.tryLock()) {
            if (lock == null) throw busy();
            if (Files.exists(destination, NOFOLLOW_LINKS)) {
                throw new InstallRejected("BACKUP_DESTINATION_EXISTS", "The backup destination is already present");
            }
            Path staged = Files.createTempFile(parent, ".sqlite-backup-", ".tmp");
            try {
                try (var database = DriverManager.getConnection("jdbc:sqlite:" + source.toUri().toASCIIString() + "?mode=ro")) {
                    var sqlite = database.unwrap(SQLiteConnection.class);
                    int result = sqlite.getDatabase().backup("main", staged.toString(), null);
                    if (result != 0) throw new SQLException("SQLite online backup did not complete");
                }
                check(staged);
                try (var writer = FileChannel.open(staged, WRITE, NOFOLLOW_LINKS)) {
                    writer.force(true);
                }
                var receipt = new Receipt(digest(staged), Files.size(staged));
                Files.move(staged, destination, ATOMIC_MOVE);
                return receipt;
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (OverlappingFileLockException busy) {
            throw busy();
        }
    }

    private static void check(Path backup) throws SQLException {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + backup); var sql = database.createStatement()) {
            try (var mode = sql.executeQuery("PRAGMA journal_mode=DELETE")) {
                if (!mode.next() || !"delete".equalsIgnoreCase(mode.getString(1))) {
                    throw new SQLException("Cannot close the backup into one standalone file");
                }
            }
            try (var health = sql.executeQuery("PRAGMA integrity_check")) {
                if (!health.next() || !"ok".equals(health.getString(1)) || health.next()) {
                    throw new InstallRejected("BACKUP_INTEGRITY_FAILED", "SQLite backup integrity check failed");
                }
            }
        }
    }

    private static String digest(Path path) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return "sha256:" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Java runtime lacks SHA-256", impossible);
        }
    }

    private static InstallRejected busy() {
        return new InstallRejected("BACKUP_IN_PROGRESS", "Another local backup is in progress");
    }
}
