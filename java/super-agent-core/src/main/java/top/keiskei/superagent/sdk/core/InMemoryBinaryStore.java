package top.keiskei.superagent.sdk.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory {@link BinaryStore}. Input and output byte arrays are
 * defensively copied; metadata records contain only immutable values.
 */
public class InMemoryBinaryStore implements BinaryStore {
    private static final Comparator<AttachmentRef> ATTACHMENT_ORDER =
            Comparator.comparing(AttachmentRef::createdAt).thenComparing(AttachmentRef::id);
    private static final Comparator<ArtifactRef> ARTIFACT_ORDER =
            Comparator.comparing(ArtifactRef::createdAt).thenComparing(ArtifactRef::id);

    private final Map<String, StoredAttachment> attachments = new ConcurrentHashMap<>();
    private final Map<String, StoredArtifact> artifacts = new ConcurrentHashMap<>();
    private final BinaryContentValidator validator;
    private final long maxAttachmentSize;
    private final long maxArtifactSize;
    private final Duration attachmentTtl;
    private final Duration artifactTtl;
    private final Clock clock;

    public InMemoryBinaryStore() {
        this(BinaryStoreSupport.DEFAULT_MAX_ATTACHMENT_SIZE,
                BinaryStoreSupport.DEFAULT_MAX_ARTIFACT_SIZE,
                BinaryStoreSupport.DEFAULT_ATTACHMENT_TTL,
                BinaryStoreSupport.DEFAULT_ARTIFACT_TTL);
    }

    public InMemoryBinaryStore(long maxAttachmentSize, long maxArtifactSize,
                               Duration attachmentTtl, Duration artifactTtl) {
        this(maxAttachmentSize, maxArtifactSize, attachmentTtl, artifactTtl,
                BinaryStoreSupport.DEFAULT_SCANNER, Clock.systemUTC());
    }

    public InMemoryBinaryStore(long maxAttachmentSize, long maxArtifactSize,
                               Duration attachmentTtl, Duration artifactTtl, Clock clock) {
        this(maxAttachmentSize, maxArtifactSize, attachmentTtl, artifactTtl,
                BinaryStoreSupport.DEFAULT_SCANNER, clock);
    }

    public InMemoryBinaryStore(long maxAttachmentSize, long maxArtifactSize,
                               Duration attachmentTtl, Duration artifactTtl,
                               ContentScanner contentScanner, Clock clock) {
        this.maxAttachmentSize = BinaryStoreSupport.maxSize(maxAttachmentSize, "maxAttachmentSize");
        this.maxArtifactSize = BinaryStoreSupport.maxSize(maxArtifactSize, "maxArtifactSize");
        this.attachmentTtl = BinaryStoreSupport.ttl(attachmentTtl, "attachmentTtl");
        this.artifactTtl = BinaryStoreSupport.ttl(artifactTtl, "artifactTtl");
        this.validator = new BinaryContentValidator(contentScanner);
        this.clock = BinaryStoreSupport.clock(clock);
    }

    @Override
    public AttachmentRef saveAttachment(String tenantId, String sessionId, String name,
                                        String mimeType, byte[] content) {
        String tenant = BinaryStoreSupport.identifier(tenantId, "tenantId");
        String session = BinaryStoreSupport.identifier(sessionId, "sessionId");
        BinaryContentValidator.ValidatedContent validated =
                validator.validate(name, mimeType, content, maxAttachmentSize);
        Instant createdAt = BinaryStoreSupport.now(clock);
        String id = UUID.randomUUID().toString();
        AttachmentRef reference = new AttachmentRef(id, tenant, session, validated.name(), validated.mimeType(),
                validated.size(), validated.sha256(), createdAt,
                BinaryStoreSupport.expiresAt(createdAt, attachmentTtl));
        attachments.put(id, new StoredAttachment(reference, validated.content()));
        return reference;
    }

    @Override
    public Optional<AttachmentRef> attachment(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        StoredAttachment stored = attachments.get(key);
        if (stored == null || BinaryStoreSupport.expired(stored.reference.expiresAt(), BinaryStoreSupport.now(clock))) {
            return Optional.empty();
        }
        return Optional.of(stored.reference);
    }

    @Override
    public byte[] attachmentContent(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        StoredAttachment stored = attachments.get(key);
        if (stored == null || BinaryStoreSupport.expired(stored.reference.expiresAt(), BinaryStoreSupport.now(clock))) {
            throw BinaryStoreSupport.notFound("Attachment", key);
        }
        BinaryContentValidator.verifyStoredContent(stored.content, stored.reference.size(),
                stored.reference.sha256(), "attachment");
        return stored.content.clone();
    }

    @Override
    public List<AttachmentRef> attachments(String tenantId, String sessionId) {
        String tenant = BinaryStoreSupport.identifier(tenantId, "tenantId");
        String session = BinaryStoreSupport.identifier(sessionId, "sessionId");
        Instant now = BinaryStoreSupport.now(clock);
        return attachments.values().stream()
                .map(stored -> stored.reference)
                .filter(reference -> reference.tenantId().equals(tenant) && reference.sessionId().equals(session))
                .filter(reference -> !BinaryStoreSupport.expired(reference.expiresAt(), now))
                .sorted(ATTACHMENT_ORDER)
                .toList();
    }

    @Override
    public ArtifactRef saveArtifact(String tenantId, String sessionId, String runId,
                                    String name, String mimeType, byte[] content) {
        String tenant = BinaryStoreSupport.identifier(tenantId, "tenantId");
        String session = BinaryStoreSupport.identifier(sessionId, "sessionId");
        String run = BinaryStoreSupport.identifier(runId, "runId");
        BinaryContentValidator.ValidatedContent validated =
                validator.validate(name, mimeType, content, maxArtifactSize);
        Instant createdAt = BinaryStoreSupport.now(clock);
        String id = UUID.randomUUID().toString();
        ArtifactRef reference = new ArtifactRef(id, tenant, session, run, validated.name(), validated.mimeType(),
                validated.size(), validated.sha256(), createdAt,
                BinaryStoreSupport.expiresAt(createdAt, artifactTtl));
        artifacts.put(id, new StoredArtifact(reference, validated.content()));
        return reference;
    }

    @Override
    public Optional<ArtifactRef> artifact(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        StoredArtifact stored = artifacts.get(key);
        if (stored == null || BinaryStoreSupport.expired(stored.reference.expiresAt(), BinaryStoreSupport.now(clock))) {
            return Optional.empty();
        }
        return Optional.of(stored.reference);
    }

    @Override
    public byte[] artifactContent(String id) {
        String key = BinaryStoreSupport.identifier(id, "id");
        StoredArtifact stored = artifacts.get(key);
        if (stored == null || BinaryStoreSupport.expired(stored.reference.expiresAt(), BinaryStoreSupport.now(clock))) {
            throw BinaryStoreSupport.notFound("Artifact", key);
        }
        BinaryContentValidator.verifyStoredContent(stored.content, stored.reference.size(),
                stored.reference.sha256(), "artifact");
        return stored.content.clone();
    }

    @Override
    public List<ArtifactRef> artifacts(String runId) {
        String run = BinaryStoreSupport.identifier(runId, "runId");
        Instant now = BinaryStoreSupport.now(clock);
        return artifacts.values().stream()
                .map(stored -> stored.reference)
                .filter(reference -> reference.runId().equals(run))
                .filter(reference -> !BinaryStoreSupport.expired(reference.expiresAt(), now))
                .sorted(ARTIFACT_ORDER)
                .toList();
    }

    @Override
    public void deleteExpired() {
        Instant now = BinaryStoreSupport.now(clock);
        attachments.entrySet().removeIf(entry ->
                BinaryStoreSupport.expired(entry.getValue().reference.expiresAt(), now));
        artifacts.entrySet().removeIf(entry ->
                BinaryStoreSupport.expired(entry.getValue().reference.expiresAt(), now));
    }

    private record StoredAttachment(AttachmentRef reference, byte[] content) {
    }

    private record StoredArtifact(ArtifactRef reference, byte[] content) {
    }
}
