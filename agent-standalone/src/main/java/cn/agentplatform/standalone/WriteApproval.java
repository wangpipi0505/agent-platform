package cn.agentplatform.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.Console;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class WriteApproval {
    private static final ObjectMapper JSON = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int RECEIPT_MAX_BYTES = 8 * 1024;
    private static final int MAX_VALIDITY_SECONDS = 900;
    private static final String CONFIRMATION = "confirmation";
    private static final String RECONCILIATION = "reconciliation";
    private static final String APPROVE = "APPROVE";
    private static final String DENY = "DENY";
    private static final String APPLIED = "APPLIED";
    private static final String NOT_APPLIED = "NOT_APPLIED";
    private final Map<String, byte[]> reviewers;
    private final Path pending;
    private final Path approved;
    private final Clock clock;
    private final Duration validity;

    record Receipt(String kind, String id, String actionSha, String reviewer, Instant time,
                   String decision, String evidence, String mac) {}

    private WriteApproval(Map<String, byte[]> reviewers, Path pending, Path approved, Clock clock, Duration validity) {
        this.reviewers = Map.copyOf(reviewers);
        this.pending = pending;
        this.approved = approved;
        this.clock = clock;
        this.validity = validity;
    }

    static WriteApproval read(JsonNode settings, Path configDirectory, Path spoolOverride, Clock clock)
            throws IOException {
        if (settings == null || settings.isMissingNode()) settings = JSON.createObjectNode();
        if (!settings.isObject()
                || !Set.of("reviewers", "spool", "validitySeconds")
                .containsAll(settings.properties().stream().map(Map.Entry::getKey).toList())) {
            throw invalidConfiguration();
        }
        var seconds = settings.path("validitySeconds");
        if (!seconds.isMissingNode() && (!seconds.isIntegralNumber() || !seconds.canConvertToInt()
                || seconds.intValue() < 1 || seconds.intValue() > MAX_VALIDITY_SECONDS)) throw invalidConfiguration();
        Duration validity = Duration.ofSeconds(seconds.asInt(MAX_VALIDITY_SECONDS));
        var configured = settings.path("reviewers");
        if (!configured.isMissingNode() && !configured.isObject()) throw invalidConfiguration();
        Map<String, byte[]> reviewers = new HashMap<>();
        var fingerprints = new HashSet<String>();
        for (var field : configured.properties()) {
            String name = field.getKey();
            String reference = field.getValue().textValue();
            if (!reviewerName(name) || reference == null || !LocalSecret.reference(reference)) throw invalidConfiguration();
            byte[] key = LocalSecret.read(reference, configDirectory, "WRITE_REVIEWER_SECRET_UNAVAILABLE").getBytes(UTF_8);
            if (key.length < 32 || !fingerprints.add(ConfirmedWrites.digest(key))) throw invalidConfiguration();
            reviewers.put(name, key);
        }
        var configuredSpool = settings.path("spool");
        if (!configuredSpool.isMissingNode() && (!configuredSpool.isTextual() || configuredSpool.asText().isBlank())) {
            throw invalidConfiguration();
        }
        Path spool = spoolOverride == null && configuredSpool.isTextual() ? Path.of(configuredSpool.asText()) : spoolOverride;
        if (spool == null) return new WriteApproval(reviewers, null, null, clock, validity);
        if (reviewers.isEmpty()) throw invalidConfiguration();
        Path root = configDirectory.resolve(spool).toAbsolutePath().normalize();
        ensureDirectory(root);
        Path pending = root.resolve("pending");
        Path approved = root.resolve("approved");
        ensureDirectory(pending);
        ensureDirectory(approved);
        return new WriteApproval(reviewers, pending, approved, clock, validity);
    }

    boolean available() {
        return !reviewers.isEmpty();
    }

    Duration validity() {
        return validity;
    }

    String reviewerFingerprint(String reviewer) {
        var key = reviewers.get(reviewer);
        return key == null ? null : ConfirmedWrites.digest(key);
    }

    List<ObjectNode> list(WriteLedger ledger) throws SQLException {
        return ledger.reviews().stream().map(WriteApproval::view).toList();
    }

    ObjectNode interactiveConfirm(WriteLedger ledger, String id, Console terminal) throws SQLException {
        String reviewer = authenticate(terminal);
        var review = ledger.review(id);
        if (review.decision().state() != WriteLedger.State.PENDING) throw confirmationRequired();
        terminal.writer().println(view(review).toPrettyString());
        terminal.flush();
        String decision = terminal.readLine("Type APPROVE or DENY: ");
        if (!isDecision(CONFIRMATION, decision)) throw confirmationRequired();
        ledger.decide(id, review.action().argumentsDigest(), reviewer, APPROVE.equals(decision), clock.instant());
        return view(ledger.review(id));
    }

    ObjectNode interactiveReconcile(WriteLedger ledger, String id, String evidence, Console terminal) throws SQLException {
        String reviewer = authenticate(terminal);
        var review = ledger.review(id);
        if (review.decision().state() != WriteLedger.State.UNKNOWN) {
            throw new InstallRejected("WRITE_NOT_UNKNOWN", "No unresolved write matches this review");
        }
        if (!digest(evidence)) throw invalidReceipt();
        terminal.writer().println(view(review).put("evidenceSha256", evidence).toPrettyString());
        terminal.flush();
        String decision = terminal.readLine("Type APPLIED or NOT_APPLIED after verifying the downstream outcome: ");
        if (!isDecision(RECONCILIATION, decision)) throw invalidReceipt();
        ledger.reconcile(id, reviewer, APPLIED.equals(decision), evidence, clock.instant());
        return view(ledger.review(id));
    }

    ObjectNode applyReceipt(WriteLedger ledger, Path file) throws IOException, SQLException {
        return apply(ledger, readReceipt(file), null);
    }

    void publishPending(WriteLedger.Review review) throws IOException {
        publishPending(review.decision().id(), view(review));
    }

    void publishPending(String id, ObjectNode review) throws IOException {
        if (pending == null) return;
        if (!validId(id)) throw invalidReceipt();
        Path target = pending.resolve(id + ".json");
        if (!Files.isDirectory(pending, NOFOLLOW_LINKS)) throw invalidConfiguration();
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) throw invalidReceipt();
            return;
        }
        Path temporary = Files.createTempFile(pending, ".write-review-", ".tmp");
        try {
            byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(review);
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, target, ATOMIC_MOVE);
            } catch (FileAlreadyExistsException concurrent) {
                if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) throw concurrent;
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void poll(WriteLedger ledger, String id) throws IOException, SQLException {
        if (approved == null) return;
        if (!validId(id) || !Files.isDirectory(approved, NOFOLLOW_LINKS)) throw invalidReceipt();
        Path receipt = approved.resolve(id + ".json");
        if (Files.exists(receipt, NOFOLLOW_LINKS)) apply(ledger, readReceipt(receipt), id);
    }

    Receipt pollVerified(String id) throws IOException {
        if (approved == null) return null;
        if (!validId(id) || !Files.isDirectory(approved, NOFOLLOW_LINKS)) throw invalidReceipt();
        Path path = approved.resolve(id + ".json");
        if (!Files.exists(path, NOFOLLOW_LINKS)) return null;
        var receipt = readVerified(path);
        if (!id.equals(receipt.id()) || !CONFIRMATION.equals(receipt.kind())) throw invalidReceipt();
        return receipt;
    }

    Receipt readVerified(Path file) throws IOException {
        var receipt = readReceipt(file);
        verifySignature(receipt);
        return receipt;
    }

    private ObjectNode apply(WriteLedger ledger, Receipt receipt, String expectedApprovalId) throws SQLException {
        if (expectedApprovalId != null
                && (!expectedApprovalId.equals(receipt.id()) || !CONFIRMATION.equals(receipt.kind()))) throw invalidReceipt();
        verifySignature(receipt);
        var review = ledger.review(receipt.id());
        if (!actionSha(review).equals(receipt.actionSha()) || receipt.time().isAfter(clock.instant())) throw invalidReceipt();
        if (CONFIRMATION.equals(receipt.kind())) {
            applyConfirmation(ledger, receipt, review);
        } else {
            ledger.reconcile(receipt.id(), receipt.reviewer(), APPLIED.equals(receipt.decision()), receipt.evidence(), receipt.time());
        }
        return view(ledger.review(receipt.id()));
    }

    private void verifySignature(Receipt receipt) {
        byte[] key = reviewers.get(receipt.reviewer());
        if (key == null || !MessageDigest.isEqual(mac(receipt, key), HexFormat.of().parseHex(receipt.mac()))) {
            throw invalidReceipt();
        }
    }

    private static void applyConfirmation(WriteLedger ledger, Receipt receipt, WriteLedger.Review review) throws SQLException {
        boolean approve = APPROVE.equals(receipt.decision());
        var state = review.decision().state();
        if (state != WriteLedger.State.PENDING) {
            if (approve == (state == WriteLedger.State.DENIED)) throw confirmationRequired();
            return;
        }
        try {
            ledger.decide(receipt.id(), review.action().argumentsDigest(), receipt.reviewer(), approve, receipt.time());
        } catch (InstallRejected concurrent) {
            var current = ledger.review(receipt.id()).decision().state();
            if (!"CONFIRMATION_REQUIRED".equals(concurrent.code()) || current == WriteLedger.State.PENDING
                    || approve == (current == WriteLedger.State.DENIED)) throw concurrent;
        }
    }

    private static Receipt readReceipt(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw invalidReceipt();
        byte[] raw;
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            raw = input.readNBytes(RECEIPT_MAX_BYTES + 1);
        }
        if (raw.length == 0 || raw.length > RECEIPT_MAX_BYTES) throw invalidReceipt();
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || !node.isObject()) throw invalidReceipt();
            String kind = node.path("kind").textValue();
            String id = node.path("approvalId").textValue();
            String action = node.path("actionSha256").textValue();
            String reviewer = node.path("reviewer").textValue();
            String decision = node.path("decision").textValue();
            String time = node.path("decidedAt").textValue();
            String mac = node.path("mac").textValue();
            String evidence = node.path("evidenceSha256").textValue();
            boolean validEvidence = CONFIRMATION.equals(kind) ? !node.has("evidenceSha256") : digest(evidence);
            if (!validId(id) || !digest(action) || !reviewerName(reviewer) || !isDecision(kind, decision)
                    || !validEvidence || time == null || mac == null || !mac.matches("[a-f0-9]{64}")
                    || node.size() != (evidence == null ? 7 : 8)) throw invalidReceipt();
            Instant reviewedAt = Instant.parse(time);
            reviewedAt.toEpochMilli();
            return new Receipt(kind, id, action, reviewer, reviewedAt, decision, evidence, mac);
        } catch (DateTimeException | ArithmeticException | com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw invalidReceipt();
        }
    }

    private static byte[] mac(Receipt receipt, byte[] key) {
        String payload = String.join("\n", "agent-platform.write-confirmation.v1", receipt.kind(), receipt.id(),
                receipt.actionSha(), receipt.reviewer(), receipt.time().toString(), receipt.decision(),
                receipt.evidence() == null ? "" : receipt.evidence()) + "\n";
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(UTF_8));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 unavailable", impossible);
        }
    }

    String authenticate(Console terminal) {
        if (terminal == null) {
            throw new InstallRejected("CONFIRMATION_TTY_REQUIRED", "Use an authenticated terminal or a signed local receipt");
        }
        String reviewer = terminal.readLine("Reviewer: ");
        byte[] expected = reviewer == null ? null : reviewers.get(reviewer);
        char[] supplied = terminal.readPassword("Reviewer key: ");
        if (supplied == null) throw invalidReceipt();
        var encoded = UTF_8.encode(CharBuffer.wrap(supplied));
        byte[] checked = new byte[encoded.remaining()];
        encoded.get(checked);
        try {
            if (expected == null || !MessageDigest.isEqual(expected, checked)) throw invalidReceipt();
        } finally {
            Arrays.fill(supplied, (char) 0);
            Arrays.fill(checked, (byte) 0);
            if (encoded.hasArray()) Arrays.fill(encoded.array(), (byte) 0);
        }
        return reviewer;
    }

    private static ObjectNode binding(WriteLedger.Review review) {
        var action = review.action();
        var expires = action.intentExpiresAt();
        return JSON.createObjectNode().put("approvalId", review.decision().id()).put("tenant", review.tenant())
                .put("appCode", review.application()).put("releaseId", action.releaseId()).put("userKey", action.user())
                .put("sessionId", action.session()).put("runId", action.run()).put("callId", action.call())
                .put("toolCode", action.tool()).put("toolVersion", action.toolVersion())
                .put("argumentsSha256", action.argumentsDigest()).put("intentId", action.intentId())
                .put("intentExpiresAt", expires == null ? null : expires.toString())
                .put("confirmationExpiresAt", review.expiresAt().toString());
    }

    private static String actionSha(WriteLedger.Review review) {
        return ConfirmedWrites.digest(binding(review).toString().getBytes(UTF_8));
    }

    private static ObjectNode view(WriteLedger.Review review) {
        var result = binding(review).put("actionSha256", actionSha(review)).put("state", review.decision().state().name());
        if (review.decision().outcomeDigest() != null) result.put("outcomeDigest", review.decision().outcomeDigest());
        return result;
    }

    private static void ensureDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw invalidConfiguration();
    }

    private static boolean isDecision(String kind, String decision) {
        return CONFIRMATION.equals(kind) && (APPROVE.equals(decision) || DENY.equals(decision))
                || RECONCILIATION.equals(kind) && (APPLIED.equals(decision) || NOT_APPLIED.equals(decision));
    }

    private static boolean validId(String value) {
        return value != null && value.matches("approval_[a-f0-9]{32}");
    }

    private static boolean digest(String value) {
        return value != null && value.matches("sha256:[a-f0-9]{64}");
    }

    private static boolean reviewerName(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]{1,128}");
    }

    private static InstallRejected invalidConfiguration() {
        return new InstallRejected("WRITE_CONFIRMATION_CONFIG_INVALID", "Invalid local confirmation configuration");
    }

    private static InstallRejected invalidReceipt() {
        return new InstallRejected("CONFIRMATION_RECEIPT_INVALID", "The signed local review could not be verified");
    }

    private static InstallRejected confirmationRequired() {
        return new InstallRejected("CONFIRMATION_REQUIRED", "An active local write confirmation is required");
    }
}
