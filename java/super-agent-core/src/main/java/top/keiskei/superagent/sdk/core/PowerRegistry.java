package top.keiskei.superagent.sdk.core;

import java.util.LinkedHashMap;
import java.util.Map;

public class PowerRegistry {
    private final Map<String, PowerHandler> handlers = new LinkedHashMap<>();

    public PowerRegistry register(String id, PowerHandler handler) {
        if (handlers.containsKey(id)) throw new SuperAgentException(ErrorCode.TOOL_CAPABILITY_CONFLICT, "Duplicate power: " + id);
        handlers.put(id, handler);
        return this;
    }

    public PowerHandler get(String id) {
        PowerHandler handler = handlers.get(id);
        if (handler == null) throw new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Power not registered: " + id);
        return handler;
    }

    public Map<String, PowerHandler> all() { return Map.copyOf(handlers); }
}
