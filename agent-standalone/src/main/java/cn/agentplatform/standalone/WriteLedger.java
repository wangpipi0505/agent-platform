package cn.agentplatform.standalone;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

final class WriteLedger {
    private static final ObjectMapper DOCUMENT_BINDINGS = new ObjectMapper();
    private static final Duration CONFIRMATION_VALIDITY = Duration.ofMinutes(15);
    private static final Duration MAX_INTENT_VALIDITY = Duration.ofHours(24);
    private static final String FILE_NAME = "write-control.sqlite";
    private static final String REQUIRED_MARKER = "write-control.initialized";
    private final Path database;
    private final String tenant;
    private final String application;
    private final Clock clock;

    enum State { PENDING, APPROVED, DENIED, DISPATCHED, UNKNOWN, APPLIED, NOT_APPLIED }

    record Action(String tool, String toolVersion, String releaseId, String session, String run, String call,
                  String user, String argumentsDigest, boolean supportsIntent, String intentId,
                  Instant intentExpiresAt) {
        Action {
            if (intentExpiresAt != null) intentExpiresAt = Instant.ofEpochMilli(intentExpiresAt.toEpochMilli());
        }
    }

    record Decision(String id, State state, String outcomeDigest) {}
    record Permit(String id, String idempotencyKey) {}
    record Summary(int dispatched, int unknown) {}
    record Review(String tenant, String application, Decision decision, Action action, Instant expiresAt) {}
    private record Entry(Decision decision, Action action, long confirmationExpires) {}

    @FunctionalInterface
    private interface Update<T> {
        T apply(Connection connection) throws SQLException;
    }

    private WriteLedger(Path database, String tenant, String application, Clock clock) {
        this.database = database;
        this.tenant = tenant;
        this.application = application;
        this.clock = clock;
    }

    static WriteLedger initialize(Path root, String tenant, String application, Clock clock)
            throws IOException, SQLException {
        var ledger = new WriteLedger(root.resolve(FILE_NAME), tenant, application, clock);
        var marker = root.resolve(REQUIRED_MARKER);
        if (Files.exists(marker, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
                throw rejected("WRITE_LEDGER_INVALID", "Write state marker is not a regular file");
            }
            ledger.summary();
            return ledger;
        }
        if (Files.exists(ledger.database, NOFOLLOW_LINKS) && !Files.isRegularFile(ledger.database, NOFOLLOW_LINKS)) {
            throw rejected("WRITE_LEDGER_INVALID", "Write state is not a regular file");
        }
        try (var connection = ledger.open("rwc"); var schema = connection.createStatement()) {
            try (var journal = schema.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!journal.next() || !"wal".equalsIgnoreCase(journal.getString(1))) {
                    throw new SQLException("The write ledger requires SQLite WAL");
                }
            }
            connection.setAutoCommit(false);
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS write_scope (
                      id INTEGER PRIMARY KEY CHECK (id=1), tenant TEXT NOT NULL, app TEXT NOT NULL
                    )
                    """);
            try (var statement = statement(connection, "INSERT OR IGNORE INTO write_scope VALUES(1,?,?)",
                    tenant, application)) {
                statement.executeUpdate();
            }
            ledger.checkScope(connection);
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS write_attempt (
                      seq INTEGER PRIMARY KEY,
                      id TEXT NOT NULL UNIQUE, tool TEXT NOT NULL, tool_version TEXT NOT NULL, release_id TEXT NOT NULL,
                      session TEXT NOT NULL, run TEXT NOT NULL, call TEXT NOT NULL, user_key TEXT NOT NULL,
                      arguments_sha TEXT NOT NULL, intent_id TEXT, intent_expires INTEGER,
                      confirmation_expires INTEGER NOT NULL, state TEXT NOT NULL CHECK (
                        state IN ('PENDING','APPROVED','DENIED','DISPATCHED','UNKNOWN','APPLIED','NOT_APPLIED')
                      ),
                      reviewer TEXT, decided_at INTEGER, dispatch_key TEXT UNIQUE,
                      outcome_sha TEXT, reconciler TEXT, reconciled_at INTEGER,
                      UNIQUE(run,call), CHECK ((intent_id IS NULL) = (intent_expires IS NULL))
                    )
                    """);
            schema.executeUpdate("CREATE INDEX IF NOT EXISTS write_attempt_intent ON write_attempt(tool,intent_id,seq)");
            schema.executeUpdate("CREATE INDEX IF NOT EXISTS write_attempt_state ON write_attempt(state,tool)");
            connection.commit();
        }
        try {
            // Once provisioned, a missing ledger blocks startup instead of creating a fresh write history.
            Files.createFile(marker);
        } catch (FileAlreadyExistsException concurrent) {
            if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) throw concurrent;
        }
        return ledger;
    }

    static Summary readSummary(Path root, String tenant, String application, Clock clock) throws SQLException {
        return new WriteLedger(root.resolve(FILE_NAME), tenant, application, clock).summary();
    }

    Decision request(Action action) throws SQLException {
        requireValid(action);
        return write(connection -> {
            Entry sameCall = find(connection, "SELECT * FROM write_attempt WHERE run=? AND call=?",
                    action.run(), action.call());
            if (sameCall != null && !sameCall.action().equals(action)) {
                throw rejected("CONFIRMATION_MISMATCH", "The call already has a different confirmation binding");
            }
            Entry prior = null;
            if (action.supportsIntent()) {
                prior = find(connection, """
                        SELECT * FROM write_attempt WHERE tool=? AND intent_id=? ORDER BY seq DESC LIMIT 1
                        """, action.tool(), action.intentId());
                if (prior != null && (!prior.action().user().equals(action.user())
                        || !prior.action().argumentsDigest().equals(action.argumentsDigest())
                        || !prior.action().intentExpiresAt().equals(action.intentExpiresAt()))) {
                    throw rejected("INTENT_BINDING_CONFLICT", "The business intent already has a different binding");
                }
                if (stillOwnsIntent(prior)) return prior.decision();
            }
            if (sameCall != null) return sameCall.decision();

            long now = clock.millis();
            long expires = now + CONFIRMATION_VALIDITY.toMillis();
            Long intentExpires = action.supportsIntent() ? action.intentExpiresAt().toEpochMilli() : null;
            if (intentExpires != null) {
                if (intentExpires <= now) throw rejected("INTENT_EXPIRED", "The business intent has expired");
                if (intentExpires > now + MAX_INTENT_VALIDITY.toMillis()) {
                    throw rejected("INTENT_INVALID", "The business intent expiry exceeds the deployment limit");
                }
                expires = Math.min(expires, intentExpires);
            }
            ensureNoAmbiguousWrite(connection, action);
            String id = identifier("approval_");
            try (var insert = statement(connection, """
                    INSERT INTO write_attempt(id,tool,tool_version,release_id,session,run,call,user_key,arguments_sha,
                       intent_id,intent_expires,confirmation_expires,state)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'PENDING')
                    """, id, action.tool(), action.toolVersion(), action.releaseId(), action.session(), action.run(),
                    action.call(), action.user(), action.argumentsDigest(), action.intentId(), intentExpires, expires)) {
                insert.executeUpdate();
            }
            return new Decision(id, State.PENDING, null);
        });
    }

    // The operator adapter has authenticated the reviewer and displayed this attempt's frozen binding.
    void decide(String id, String reviewedArguments, String reviewer, boolean approve) throws SQLException {
        decide(id, reviewedArguments, reviewer, approve, clock.instant());
    }

    void decide(String id, String reviewedArguments, String reviewer, boolean approve, Instant decidedAt) throws SQLException {
        requireIdentity(reviewer);
        write(connection -> {
            var entry = requireEntry(connection, id);
            if (!entry.action().argumentsDigest().equals(reviewedArguments)) throw mismatch();
            if (entry.decision().state() != State.PENDING) throw confirmationRequired();
            long now = clock.millis();
            if (now >= entry.confirmationExpires()) throw expiredConfirmation();
            if (decidedAt.toEpochMilli() > now || decidedAt.toEpochMilli() >= entry.confirmationExpires()) {
                throw rejected("CONFIRMATION_RECEIPT_INVALID", "The confirmation time is outside the review period");
            }
            try (var update = statement(connection, """
                    UPDATE write_attempt SET state=?,reviewer=?,decided_at=? WHERE id=?
                    """, approve ? "APPROVED" : "DENIED", reviewer, decidedAt.toEpochMilli(), id)) {
                update.executeUpdate();
            }
            return null;
        });
    }

    Permit claim(String id, Action action) throws SQLException {
        return write(connection -> {
            var selected = requireEntry(connection, id);
            if (!selected.action().equals(action)) throw mismatch();
            if (selected.decision().state() != State.APPROVED) throw confirmationRequired();
            if (clock.millis() >= selected.confirmationExpires()) throw expiredConfirmation();
            ensureNoAmbiguousWrite(connection, action);
            String key = identifier("dispatch_");
            try (var update = statement(connection, """
                    UPDATE write_attempt SET state='DISPATCHED',dispatch_key=? WHERE id=?
                    """, key, id)) {
                update.executeUpdate();
            }
            // The caller receives authority for one outbound attempt only after the transaction commits.
            return new Permit(id, key);
        });
    }

    void applied(Permit permit, String verifiedOutcome) throws SQLException {
        requireDigest(verifiedOutcome);
        closeDispatch(permit, "APPLIED", verifiedOutcome);
    }

    void persistDocumentBinding(String dispatchKey, LocalDocumentService.Binding binding) throws SQLException {
        write(connection -> {
            var attempt = find(connection, "SELECT * FROM write_attempt WHERE dispatch_key=? AND state='DISPATCHED'", dispatchKey);
            if (attempt == null || !documentMatches(attempt.action(), binding)) throw mismatch();
            try (var schema = connection.createStatement()) {
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS write_document_request (
                          attempt_id TEXT PRIMARY KEY REFERENCES write_attempt(id), invocation TEXT NOT NULL
                        )
                        """);
            }
            try (var insert = statement(connection, "INSERT INTO write_document_request(attempt_id,invocation) VALUES(?,?)",
                    attempt.decision().id(), DOCUMENT_BINDINGS.valueToTree(binding).toString())) {
                insert.executeUpdate();
            }
            return null;
        });
    }

    LocalDocumentService.Binding documentBinding(String id) throws SQLException {
        try (var connection = open("ro")) {
            checkScope(connection);
            var attempt = requireEntry(connection, id);
            if (attempt.decision().state() != State.UNKNOWN || !"doc_docx_write".equals(attempt.action().tool())) {
                throw rejected("WRITE_NOT_UNKNOWN", "No unresolved document write matches this review");
            }
            try (var schema = connection.createStatement(); var table = schema.executeQuery("""
                    SELECT 1 FROM sqlite_master WHERE type='table' AND name='write_document_request'
                    """)) {
                if (!table.next()) return null;
            }
            try (var select = statement(connection, "SELECT invocation FROM write_document_request WHERE attempt_id=?", id);
                    var row = select.executeQuery()) {
                if (!row.next()) return null;
                try {
                    var binding = DOCUMENT_BINDINGS.readValue(row.getString(1), LocalDocumentService.Binding.class);
                    if (!documentMatches(attempt.action(), binding)) throw mismatch();
                    return binding;
                } catch (IOException malformed) {
                    throw mismatch();
                }
            }
        }
    }

    private static boolean documentMatches(Action action, LocalDocumentService.Binding binding) {
        return "doc_docx_write".equals(action.tool()) && action.tool().equals(binding.skill())
                && action.releaseId().equals(binding.release()) && action.user().equals(binding.user())
                && action.session().equals(binding.session()) && action.run().equals(binding.run());
    }

    void outcomeUnknown(Permit permit) throws SQLException {
        closeDispatch(permit, "UNKNOWN", null);
    }

    void notSent(Permit permit, String evidence) throws SQLException {
        requireDigest(evidence);
        closeDispatch(permit, "NOT_APPLIED", evidence);
    }

    private void closeDispatch(Permit permit, String state, String verifiedOutcome) throws SQLException {
        write(connection -> {
            try (var update = statement(connection, """
                    UPDATE write_attempt SET state=?,outcome_sha=? WHERE id=? AND dispatch_key=? AND state='DISPATCHED'
                    """, state, verifiedOutcome, permit.id(), permit.idempotencyKey())) {
                if (update.executeUpdate() != 1) throw rejected("DISPATCH_NOT_ACTIVE", "No active dispatch matches this permit");
            }
            return null;
        });
    }

    int recoverInterrupted() throws SQLException {
        // Lite calls this under the exclusive runtime lock, after the previous process has released it.
        return write(connection -> {
            try (var update = connection.createStatement()) {
                return update.executeUpdate("UPDATE write_attempt SET state='UNKNOWN' WHERE state='DISPATCHED'");
            }
        });
    }

    // Only a trusted result lookup or authenticated local reviewer may supply conclusive evidence here.
    void reconcile(String id, String reviewer, boolean applied, String verifiedEvidence) throws SQLException {
        reconcile(id, reviewer, applied, verifiedEvidence, clock.instant());
    }

    void reconcile(String id, String reviewer, boolean applied, String verifiedEvidence, Instant reviewedAt) throws SQLException {
        requireIdentity(reviewer);
        requireDigest(verifiedEvidence);
        write(connection -> {
            if (reviewedAt.toEpochMilli() > clock.millis()) {
                throw rejected("CONFIRMATION_RECEIPT_INVALID", "The reconciliation time is in the future");
            }
            try (var update = statement(connection, """
                    UPDATE write_attempt SET state=?,outcome_sha=?,reconciler=?,reconciled_at=? WHERE id=? AND state='UNKNOWN'
                    """, applied ? "APPLIED" : "NOT_APPLIED", verifiedEvidence, reviewer, reviewedAt.toEpochMilli(), id)) {
                if (update.executeUpdate() != 1) throw rejected("WRITE_NOT_UNKNOWN", "No unresolved write matches this review");
            }
            return null;
        });
    }

    Review review(String id) throws SQLException {
        try (var connection = open("ro")) {
            checkScope(connection);
            return toReview(requireEntry(connection, id));
        }
    }

    List<Review> reviews() throws SQLException {
        try (var connection = open("ro")) {
            checkScope(connection);
            try (var query = statement(connection, """
                    SELECT * FROM write_attempt
                    WHERE state IN ('DISPATCHED','UNKNOWN')
                       OR (state IN ('PENDING','APPROVED') AND confirmation_expires>?)
                    ORDER BY seq
                    """, clock.millis()); var rows = query.executeQuery()) {
                List<Review> reviews = new ArrayList<>();
                while (rows.next()) reviews.add(toReview(entry(rows)));
                return List.copyOf(reviews);
            }
        }
    }

    private Review toReview(Entry entry) {
        return new Review(tenant, application, entry.decision(), entry.action(),
                Instant.ofEpochMilli(entry.confirmationExpires()));
    }

    Summary summary() throws SQLException {
        if (!Files.isRegularFile(database, NOFOLLOW_LINKS)) {
            throw rejected("WRITE_LEDGER_UNAVAILABLE", "No write ledger is available for this installation");
        }
        try (var connection = open("ro")) {
            checkScope(connection);
            try (var query = connection.createStatement(); var rows = query.executeQuery("""
                    SELECT coalesce(sum(state='DISPATCHED'),0),coalesce(sum(state='UNKNOWN'),0) FROM write_attempt
                    """)) {
                if (!rows.next()) throw new SQLException("Write ledger status unavailable");
                return new Summary(rows.getInt(1), rows.getInt(2));
            }
        }
    }

    private boolean stillOwnsIntent(Entry prior) {
        if (prior == null) return false;
        return switch (prior.decision().state()) {
            case APPLIED, DISPATCHED, UNKNOWN -> true;
            case APPROVED, PENDING -> clock.millis() < prior.confirmationExpires();
            case DENIED, NOT_APPLIED -> false;
        };
    }

    private static void ensureNoAmbiguousWrite(Connection connection, Action action) throws SQLException {
        // An unresolved write without a business id pauses the tool, including attempts with later tool versions.
        try (var query = statement(connection, """
                SELECT 1 FROM write_attempt WHERE tool=? AND state IN ('DISPATCHED','UNKNOWN')
                    AND (intent_id IS NULL OR ? IS NULL OR intent_id=?) LIMIT 1
                """, action.tool(), action.intentId(), action.intentId()); var row = query.executeQuery()) {
            if (row.next()) {
                throw rejected("TOOL_RECONCILIATION_REQUIRED", "A prior write must be reconciled first");
            }
        }
    }

    private Connection open(String mode) throws SQLException {
        var properties = new Properties();
        properties.setProperty("busy_timeout", "5000");
        if (!"ro".equals(mode)) {
            properties.setProperty("transaction_mode", "IMMEDIATE");
            properties.setProperty("synchronous", "FULL");
        }
        return DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=" + mode, properties);
    }

    private void checkScope(Connection connection) throws SQLException {
        try (var query = connection.createStatement(); var row = query.executeQuery("SELECT tenant,app FROM write_scope WHERE id=1")) {
            if (!row.next() || !tenant.equals(row.getString(1)) || !application.equals(row.getString(2))) {
                throw rejected("WRITE_LEDGER_SCOPE_MISMATCH", "The write ledger belongs to a different installation");
            }
        }
    }

    private <T> T write(Update<T> update) throws SQLException {
        try (var connection = open("rw")) {
            connection.setAutoCommit(false);
            try {
                checkScope(connection);
                T value = update.apply(connection);
                connection.commit();
                return value;
            } catch (RuntimeException | SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    private static Entry requireEntry(Connection connection, String id) throws SQLException {
        var entry = find(connection, "SELECT * FROM write_attempt WHERE id=?", id);
        if (entry == null) throw confirmationRequired();
        return entry;
    }

    private static Entry find(Connection connection, String sql, Object... parameters) throws SQLException {
        try (var query = statement(connection, sql, parameters); var row = query.executeQuery()) {
            return row.next() ? entry(row) : null;
        }
    }

    private static Entry entry(ResultSet row) throws SQLException {
        String intent = row.getString("intent_id");
        var action = new Action(row.getString("tool"), row.getString("tool_version"), row.getString("release_id"),
                row.getString("session"), row.getString("run"), row.getString("call"), row.getString("user_key"),
                row.getString("arguments_sha"), intent != null, intent,
                intent == null ? null : Instant.ofEpochMilli(row.getLong("intent_expires")));
        return new Entry(decision(row), action, row.getLong("confirmation_expires"));
    }

    private static Decision decision(ResultSet row) throws SQLException {
        return new Decision(row.getString("id"), State.valueOf(row.getString("state")), row.getString("outcome_sha"));
    }

    private static PreparedStatement statement(Connection connection, String sql, Object... parameters) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            for (int index = 0; index < parameters.length; index++) statement.setObject(index + 1, parameters[index]);
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }

    private static void requireValid(Action action) {
        for (String id : new String[] {action.tool(), action.toolVersion(), action.run(), action.call(), action.session()}) {
            requireIdentity(id);
        }
        requireIdentity(action.user());
        requireDigest(action.releaseId());
        requireDigest(action.argumentsDigest());
        boolean hasIntent = action.intentId() != null;
        if (hasIntent != action.supportsIntent() || (action.intentExpiresAt() != null) != hasIntent) {
            throw rejected("INTENT_INVALID", "A supported intent has both an identifier and its original expiry");
        }
        if (hasIntent) requireIdentity(action.intentId());
    }

    private static void requireIdentity(String value) {
        if (value == null || !value.matches("[\\x21-\\x7E]{1,128}") || value.indexOf(',') >= 0) {
            throw rejected("WRITE_ID_INVALID", "Write identities require a bounded, printable identifier");
        }
    }

    private static void requireDigest(String value) {
        if (value == null || !value.matches("sha256:[a-f0-9]{64}")) {
            throw rejected("WRITE_DIGEST_INVALID", "Write confirmation and review require a SHA-256 digest");
        }
    }

    private static String identifier(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    private static InstallRejected rejected(String code, String reason) {
        return new InstallRejected(code, reason);
    }

    private static InstallRejected confirmationRequired() {
        return rejected("CONFIRMATION_REQUIRED", "An active local write confirmation is required");
    }

    private static InstallRejected expiredConfirmation() {
        return rejected("CONFIRMATION_EXPIRED", "The local write confirmation has expired");
    }

    private static InstallRejected mismatch() {
        return rejected("CONFIRMATION_MISMATCH", "The confirmation belongs to a different frozen action");
    }
}
