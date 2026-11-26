package top.keiskei.superagent.sdk.core;

/**
 * Optional additional content inspection SPI. Built-in MIME, active-content,
 * size and document-container checks always run before this scanner.
 *
 * <p>Implementations must not execute content or start external processes. The
 * supplied byte array is a defensive copy and may be retained or modified by
 * the scanner without changing the persisted content.</p>
 */
@FunctionalInterface
public interface ContentScanner {
    void scan(byte[] content, String detectedMimeType);
}
