package top.keiskei.superagent.sdk.core;

/**
 * Immutable normalized multimodal message content.
 */
public record ModelContentPart(String type, String text, String mimeType, String data, String name) {
    public ModelContentPart {
        if (!"text".equals(type) && !"image".equals(type) && !"file".equals(type)) {
            throw new IllegalArgumentException("Content part type must be text, image, or file");
        }
        mimeType = mimeType == null ? null : mimeType.trim();
        switch (type) {
            case "text" -> requireNonBlank(text, "text", type);
            case "image" -> {
                requireNonBlank(mimeType, "mimeType", type);
                requireNonBlank(data, "data", type);
            }
            case "file" -> {
                requireNonBlank(name, "name", type);
                requireNonBlank(mimeType, "mimeType", type);
                requireNonBlank(data, "data", type);
            }
            default -> throw new IllegalArgumentException("Content part type must be text, image, or file");
        }
    }

    public static ModelContentPart text(String text) {
        return new ModelContentPart("text", text, null, null, null);
    }

    public static ModelContentPart image(String base64Data, String mimeType) {
        return new ModelContentPart("image", null, mimeType, base64Data, null);
    }

    public static ModelContentPart file(String name, String mimeType, String base64Data) {
        return new ModelContentPart("file", null, mimeType, base64Data, name);
    }

    private static void requireNonBlank(String value, String field, String type) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required for " + type + " content parts");
        }
    }
}
