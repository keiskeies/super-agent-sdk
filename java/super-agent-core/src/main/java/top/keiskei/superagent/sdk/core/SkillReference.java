package top.keiskei.superagent.sdk.core;

import java.util.Objects;

public record SkillReference(String path, String content, String contentHash) {
    public SkillReference {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("path");
        content = Objects.requireNonNull(content, "content");
        contentHash = Objects.requireNonNull(contentHash, "contentHash");
    }
}
