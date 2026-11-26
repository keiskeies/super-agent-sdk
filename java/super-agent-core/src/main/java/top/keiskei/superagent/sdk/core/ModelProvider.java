package top.keiskei.superagent.sdk.core;

import java.util.stream.Stream;

public interface ModelProvider {
    ModelCapabilities capabilities();
    ModelResponse complete(ModelRequest request);
    Stream<ModelEvent> completeStream(ModelRequest request);
}
