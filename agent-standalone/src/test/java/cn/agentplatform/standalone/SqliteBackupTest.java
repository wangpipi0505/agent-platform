package cn.agentplatform.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteBackupTest {
    @TempDir Path root;

    @Test
    void snapshotsCommittedWalDataWhileTheSourceIsOpenAndKeepsExistingBackups() throws Exception {
        Path source = root.resolve("live.sqlite");
        Path output = root.resolve("snapshot.sqlite");
        try (var live = DriverManager.getConnection("jdbc:sqlite:" + source);
                var command = live.createStatement()) {
            command.execute("PRAGMA journal_mode=WAL");
            command.execute("PRAGMA wal_autocheckpoint=0");
            command.execute("CREATE TABLE sample (id INTEGER PRIMARY KEY,value TEXT NOT NULL)");
            command.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            command.execute("INSERT INTO sample(id,value) VALUES (1,'committed in WAL')");
            assertTrue(Files.size(root.resolve("live.sqlite-wal")) > 0);
            var mainFileOnly = Files.copy(source, root.resolve("main-only.sqlite"));
            assertEquals(0, count(mainFileOnly));

            var receipt = SqliteBackup.copy(source, output);
            assertEquals(1, count(output));
            assertEquals(Files.size(output), receipt.bytes());
            assertTrue(receipt.sha256().matches("sha256:[0-9a-f]{64}"));

            command.execute("INSERT INTO sample(id,value) VALUES (2,'committed after backup')");
            var retained = assertThrows(InstallRejected.class, () -> SqliteBackup.copy(source, output));
            assertEquals("BACKUP_DESTINATION_EXISTS", retained.code());
            assertEquals(1, count(output));
            assertEquals(2, count(source));
        }
    }

    private static int count(Path database) throws Exception {
        try (var restored = DriverManager.getConnection("jdbc:sqlite:" + database);
                var query = restored.createStatement();
                var result = query.executeQuery("SELECT count(*) FROM sample")) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }
}
