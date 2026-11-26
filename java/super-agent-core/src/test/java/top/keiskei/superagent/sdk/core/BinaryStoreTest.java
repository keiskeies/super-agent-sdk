package top.keiskei.superagent.sdk.core;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class BinaryStoreTest {
    private static final Instant START = Instant.parse("2026-11-24T10:00:00.123456789Z");
    private static final long MAX_ATTACHMENT_SIZE = 1024;
    private static final long MAX_ARTIFACT_SIZE = 2048;
    private static final Duration ATTACHMENT_TTL = Duration.ofSeconds(10);
    private static final Duration ARTIFACT_TTL = Duration.ofSeconds(20);
    private static final byte[] TEXT = "hello, binary store\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] JSON = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

    static Stream<Arguments> implementations() {
        return Stream.of(
                Arguments.of("in-memory", (StoreFactory) InMemoryFixture::new),
                Arguments.of("jdbc", (StoreFactory) JdbcFixture::new)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("implementations")
    void roundTripsMetadataAndContentWithHashesAndDefensiveCopies(String name, StoreFactory factory)
            throws Exception {
        try (Fixture fixture = factory.create()) {
            byte[] input = TEXT.clone();
            AttachmentRef attachment = fixture.store().saveAttachment(
                    "tenant-a", "session-a", "folder/sub/report.txt", "text/plain; charset=utf-8", input);
            Arrays.fill(input, (byte) 'x');

            assertThat(attachment.id()).isNotBlank();
            assertThat(attachment.tenantId()).isEqualTo("tenant-a");
            assertThat(attachment.sessionId()).isEqualTo("session-a");
            assertThat(attachment.name()).isEqualTo("report.txt");
            assertThat(attachment.mimeType()).isEqualTo("text/plain");
            assertThat(attachment.size()).isEqualTo(TEXT.length);
            assertThat(attachment.sha256()).isEqualTo(sha256(TEXT));
            assertThat(attachment.createdAt()).isEqualTo(START);
            assertThat(attachment.expiresAt()).isEqualTo(START.plus(ATTACHMENT_TTL));
            assertThat(fixture.scannedMime()).isEqualTo("text/plain");
            assertThat(fixture.store().attachment(attachment.id())).contains(attachment);
            assertThat(fixture.reopen().attachment(attachment.id())).contains(attachment);

            byte[] firstRead = fixture.store().attachmentContent(attachment.id());
            assertThat(firstRead).containsExactly(TEXT);
            Arrays.fill(firstRead, (byte) 'x');
            assertThat(fixture.store().attachmentContent(attachment.id())).containsExactly(TEXT);
            assertThat(fixture.reopen().attachmentContent(attachment.id())).containsExactly(TEXT);

            ArtifactRef artifact = fixture.store().saveArtifact(
                    "tenant-a", "session-a", "run-a", "result.json", "application/json", JSON);
            assertThat(artifact.name()).isEqualTo("result.json");
            assertThat(artifact.size()).isEqualTo(JSON.length);
            assertThat(artifact.sha256()).isEqualTo(sha256(JSON));
            assertThat(artifact.createdAt()).isEqualTo(START);
            assertThat(artifact.expiresAt()).isEqualTo(START.plus(ARTIFACT_TTL));
            assertThat(fixture.scannedMime()).isEqualTo("application/json");
            assertThat(fixture.store().artifact(artifact.id())).contains(artifact);
            assertThat(fixture.reopen().artifact(artifact.id())).contains(artifact);
            assertThat(fixture.store().artifactContent(artifact.id())).containsExactly(JSON);
            assertThat(fixture.reopen().artifactContent(artifact.id())).containsExactly(JSON);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("implementations")
    void listsAttachmentsByTenantAndSessionAndArtifactsByRun(String name, StoreFactory factory) throws Exception {
        try (Fixture fixture = factory.create()) {
            AttachmentRef first = fixture.store().saveAttachment("tenant-a", "session-a", "a.txt", "text/plain", TEXT);
            AttachmentRef secondSession = fixture.store().saveAttachment(
                    "tenant-a", "session-b", "b.txt", "text/plain", TEXT);
            AttachmentRef otherTenant = fixture.store().saveAttachment(
                    "tenant-b", "session-a", "c.txt", "text/plain", TEXT);

            assertThat(fixture.store().attachments("tenant-a", "session-a")).containsExactly(first);
            assertThat(fixture.store().attachments("tenant-a", "session-b")).containsExactly(secondSession);
            assertThat(fixture.store().attachments("tenant-b", "session-a")).containsExactly(otherTenant);
            assertThat(fixture.store().attachments("tenant-a", "missing")).isEmpty();

            ArtifactRef artifact = fixture.store().saveArtifact(
                    "tenant-a", "session-a", "run-a", "one.txt", "text/plain", TEXT);
            ArtifactRef secondArtifact = fixture.store().saveArtifact(
                    "tenant-a", "session-a", "run-a", "two.txt", "text/plain", TEXT);
            fixture.store().saveArtifact("tenant-a", "session-a", "run-b", "three.txt", "text/plain", TEXT);
            assertThat(fixture.store().artifacts("run-a")).containsExactlyInAnyOrder(artifact, secondArtifact);
            assertThat(fixture.store().artifacts("missing")).isEmpty();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("implementations")
    void missingIdsNeverReturnNullContent(String name, StoreFactory factory) throws Exception {
        try (Fixture fixture = factory.create()) {
            assertThat(fixture.store().attachment("missing")).isEmpty();
            assertThat(fixture.store().artifact("missing")).isEmpty();
            assertMissing(() -> fixture.store().attachmentContent("missing"));
            assertMissing(() -> fixture.store().artifactContent("missing"));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("implementations")
    void expirationHidesMetadataAndContentAndDeleteExpiredIsIdempotent(String name, StoreFactory factory)
            throws Exception {
        try (Fixture fixture = factory.create()) {
            AttachmentRef attachment = fixture.store().saveAttachment(
                    "tenant-a", "session-a", "a.txt", "text/plain", TEXT);
            ArtifactRef artifact = fixture.store().saveArtifact(
                    "tenant-a", "session-a", "run-a", "a.txt", "text/plain", TEXT);

            fixture.clock().advance(ATTACHMENT_TTL.minusNanos(1));
            assertThat(fixture.store().attachment(attachment.id())).contains(attachment);
            assertThat(fixture.store().attachmentContent(attachment.id())).containsExactly(TEXT);

            fixture.clock().advance(Duration.ofNanos(1));
            assertThat(fixture.store().attachment(attachment.id())).isEmpty();
            assertThat(fixture.reopen().attachment(attachment.id())).isEmpty();
            assertMissing(() -> fixture.store().attachmentContent(attachment.id()));
            assertThat(fixture.store().attachments("tenant-a", "session-a")).isEmpty();
            assertThat(fixture.store().artifact(artifact.id())).contains(artifact);

            fixture.store().deleteExpired();
            fixture.store().deleteExpired();
            assertMissing(() -> fixture.reopen().attachmentContent(attachment.id()));
            assertThat(fixture.reopen().artifactContent(artifact.id())).containsExactly(TEXT);

            fixture.clock().advance(ARTIFACT_TTL.minus(ATTACHMENT_TTL));
            assertThat(fixture.store().artifact(artifact.id())).isEmpty();
            assertMissing(() -> fixture.store().artifactContent(artifact.id()));
            assertThat(fixture.store().artifacts("run-a")).isEmpty();
            fixture.store().deleteExpired();
            assertMissing(() -> fixture.reopen().artifactContent(artifact.id()));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("implementations")
    void enforcesConfiguredSizeLimitsWithoutPersistingRejectedContent(String name, StoreFactory factory)
            throws Exception {
        try (Fixture fixture = factory.create()) {
            assertRejected(() -> fixture.store().saveAttachment("tenant-a", "session-a", "large.txt", "text/plain",
                    new byte[(int) MAX_ATTACHMENT_SIZE + 1]));
            assertRejected(() -> fixture.store().saveArtifact("tenant-a", "session-a", "run-a", "large.txt", "text/plain",
                    new byte[(int) MAX_ARTIFACT_SIZE + 1]));
            assertThat(fixture.store().attachments("tenant-a", "session-a")).isEmpty();
            assertThat(fixture.store().artifacts("run-a")).isEmpty();

            byte[] exactLimit = "a".repeat((int) MAX_ATTACHMENT_SIZE).getBytes(StandardCharsets.UTF_8);
            AttachmentRef saved = fixture.store().saveAttachment(
                    "tenant-a", "session-a", "exact.txt", "text/plain", exactLimit);
            assertThat(saved.size()).isEqualTo(MAX_ATTACHMENT_SIZE);
        }
    }

    private static void assertMissing(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        SuperAgentException error = catchThrowableOfType(callable::call, SuperAgentException.class);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND);
    }

    private static void assertRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        SuperAgentException error = catchThrowableOfType(callable::call, SuperAgentException.class);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    @FunctionalInterface
    private interface StoreFactory {
        Fixture create() throws Exception;
    }

    private interface Fixture extends AutoCloseable {
        BinaryStore store();
        BinaryStore reopen();
        MutableClock clock();
        String scannedMime();
        @Override
        void close() throws Exception;
    }

    private static final class InMemoryFixture implements Fixture {
        private final MutableClock clock = new MutableClock(START);
        private final AtomicReference<String> scannedMime = new AtomicReference<>();
        private final InMemoryBinaryStore store;
        private final InMemoryBinaryStore reopen;

        private InMemoryFixture() {
            ContentScanner scanner = (content, mimeType) -> {
                scannedMime.set(mimeType);
                Arrays.fill(content, (byte) 0);
            };
            store = new InMemoryBinaryStore(MAX_ATTACHMENT_SIZE, MAX_ARTIFACT_SIZE,
                    ATTACHMENT_TTL, ARTIFACT_TTL, scanner, clock);
            reopen = store;
        }

        @Override
        public BinaryStore store() {
            return store;
        }

        @Override
        public BinaryStore reopen() {
            return reopen;
        }

        @Override
        public MutableClock clock() {
            return clock;
        }

        @Override
        public String scannedMime() {
            return scannedMime.get();
        }

        @Override
        public void close() {
            store.deleteExpired();
            reopen.deleteExpired();
        }
    }

    private static final class JdbcFixture implements Fixture {
        private final MutableClock clock = new MutableClock(START);
        private final AtomicReference<String> scannedMime = new AtomicReference<>();
        private final JdbcDataSource dataSource = new JdbcDataSource();
        private final JdbcBinaryStore store;
        private final JdbcBinaryStore reopen;

        private JdbcFixture() {
            dataSource.setURL("jdbc:h2:mem:binary-store-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            dataSource.setUser("sa");
            ContentScanner scanner = (content, mimeType) -> {
                scannedMime.set(mimeType);
                Arrays.fill(content, (byte) 0);
            };
            store = new JdbcBinaryStore(dataSource, true, MAX_ATTACHMENT_SIZE, MAX_ARTIFACT_SIZE,
                    ATTACHMENT_TTL, ARTIFACT_TTL, scanner, clock);
            reopen = new JdbcBinaryStore(dataSource, false, MAX_ATTACHMENT_SIZE, MAX_ARTIFACT_SIZE,
                    ATTACHMENT_TTL, ARTIFACT_TTL, scanner, clock);
        }

        @Override
        public BinaryStore store() {
            return store;
        }

        @Override
        public BinaryStore reopen() {
            return reopen;
        }

        @Override
        public MutableClock clock() {
            return clock;
        }

        @Override
        public String scannedMime() {
            return scannedMime.get();
        }

        @Override
        public void close() throws SQLException {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    private static final class MutableClock extends Clock {
        private static final ZoneId UTC = ZoneId.of("UTC");
        private volatile Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
