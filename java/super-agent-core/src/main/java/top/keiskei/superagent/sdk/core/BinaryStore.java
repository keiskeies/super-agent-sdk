package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Optional;

/**
 * Tenant/session-bound persistence for attachments and run artifacts.
 *
 * <p>Metadata lookup by ID deliberately has no authorization arguments. Callers
 * must first obtain the reference and authorize its tenant/session/run ownership
 * before reading content. Missing and expired content access throws
 * {@link SuperAgentException}; metadata lookup returns {@link Optional#empty()}.</p>
 */
public interface BinaryStore {
    AttachmentRef saveAttachment(String tenantId, String sessionId, String name,
                                 String mimeType, byte[] content);

    Optional<AttachmentRef> attachment(String id);

    byte[] attachmentContent(String id);

    List<AttachmentRef> attachments(String tenantId, String sessionId);

    ArtifactRef saveArtifact(String tenantId, String sessionId, String runId,
                             String name, String mimeType, byte[] content);

    Optional<ArtifactRef> artifact(String id);

    byte[] artifactContent(String id);

    List<ArtifactRef> artifacts(String runId);

    /** Physically removes expired rows, including their binary content. */
    void deleteExpired();
}
