package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelMessageTest {
    @Test
    void createsNormalizedContentParts() {
        assertThat(ModelContentPart.text("hello"))
                .isEqualTo(new ModelContentPart("text", "hello", null, null, null));
        assertThat(ModelContentPart.image("aW1hZ2U=", " image/png "))
                .isEqualTo(new ModelContentPart("image", null, "image/png", "aW1hZ2U=", null));
        assertThat(ModelContentPart.file("notes.txt", " text/plain ", "bm90ZXM="))
                .isEqualTo(new ModelContentPart("file", null, "text/plain", "bm90ZXM=", "notes.txt"));
    }

    @Test
    void validatesContentPartTypesAndRelevantFields() {
        assertThatThrownBy(() -> new ModelContentPart(null, "hello", null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ModelContentPart("audio", null, "audio/wav", "AA==", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelContentPart.text(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelContentPart.image("AA==", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelContentPart.image(" ", "image/png"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelContentPart.file(" ", "text/plain", "AA=="))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelContentPart.file("notes.txt", null, "AA=="))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelContentPart.file("notes.txt", "text/plain", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void copiesContentPartsAndNormalizesNullLists() {
        List<ModelContentPart> mutableParts = new ArrayList<>();
        mutableParts.add(ModelContentPart.text("hello"));
        ModelMessage message = new ModelMessage("user", null, null, null, null, mutableParts);
        mutableParts.clear();

        assertThat(message.contentParts()).containsExactly(ModelContentPart.text("hello"));
        assertThatThrownBy(() -> message.contentParts().add(ModelContentPart.text("later")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(new ModelMessage("user", null, null, null, null, null).contentParts()).isEmpty();
        assertThat(new ModelMessage("user", null, null, null, (List<ModelToolCall>) null).contentParts()).isEmpty();
    }

    @Test
    void preservesLegacyConstructorsAndFactories() {
        ModelToolCall call = new ModelToolCall("call-1", "lookup", null);
        ModelMessage assistant = ModelMessage.assistant(null, List.of(call));
        ModelMessage constructed = new ModelMessage("tool", "result", "call-1", "lookup", List.of(call));

        assertThat(assistant.content()).isNull();
        assertThat(assistant.toolCalls()).containsExactly(call);
        assertThat(assistant.contentParts()).isEmpty();
        assertThat(constructed.content()).isEqualTo("result");
        assertThat(constructed.toolCallId()).isEqualTo("call-1");
        assertThat(constructed.name()).isEqualTo("lookup");
        assertThat(constructed.toolCalls()).containsExactly(call);
        assertThat(constructed.contentParts()).isEmpty();
        assertThat(ModelMessage.system("system").contentParts()).isEmpty();
        assertThat(ModelMessage.user("hello").contentParts()).isEmpty();
        assertThat(ModelMessage.assistant("done").contentParts()).isEmpty();
        assertThat(ModelMessage.tool("result", "call-1", "lookup").contentParts()).isEmpty();
    }

    @Test
    void createsUserAndAssistantMessagesFromParts() {
        List<ModelContentPart> parts = List.of(ModelContentPart.text("hello"));

        assertThat(ModelMessage.user(parts)).isEqualTo(
                new ModelMessage("user", null, null, null, List.of(), parts));
        assertThat(ModelMessage.assistant(parts)).isEqualTo(
                new ModelMessage("assistant", null, null, null, List.of(), parts));
        assertThat(ModelMessage.user((List<ModelContentPart>) null).contentParts()).isEmpty();
        assertThat(ModelMessage.assistant((List<ModelContentPart>) null).contentParts()).isEmpty();
    }
}
