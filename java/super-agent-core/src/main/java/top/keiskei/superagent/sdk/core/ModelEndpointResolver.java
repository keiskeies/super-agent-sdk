package top.keiskei.superagent.sdk.core;

import java.net.URI;

@FunctionalInterface
public interface ModelEndpointResolver {
    URI resolve(CompiledModel model);
}
