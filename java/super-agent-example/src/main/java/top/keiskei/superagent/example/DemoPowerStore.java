package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class DemoPowerStore {
    private final Map<String, Map<String, Object>> apiTests = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> uiTests = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> flows = new ConcurrentHashMap<>();
    private final Map<String, Long> projectFencingVersions = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    public synchronized Map<String, Object> createApi(String projectId, String name, long fencingToken) {
        requireFencingToken(projectId, fencingToken);
        String id = "api-" + apiTests.size() + 1;
        Map<String, Object> value = Map.of("id", id, "project-id", projectId, "name", name);
        apiTests.put(id, value);
        return value;
    }

    public synchronized Map<String, Object> createUi(String projectId, String name, long fencingToken) {
        requireFencingToken(projectId, fencingToken);
        String id = "ui-" + uiTests.size() + 1;
        Map<String, Object> value = Map.of("id", id, "project-id", projectId, "name", name);
        uiTests.put(id, value);
        return value;
    }

    public synchronized Map<String, Object> createFlow(String projectId, long fencingToken) {
        requireFencingToken(projectId, fencingToken);
        String id = "flow-" + projectId + "-" + (flows.size() + 1);
        Map<String, Object> value = Map.of("id", id, "project-id", projectId, "api-list", apiTests.values().stream().filter(item -> projectId.equals(item.get("project-id"))).toList(),
                "ui-list", uiTests.values().stream().filter(item -> projectId.equals(item.get("project-id"))).toList());
        flows.put(id, value);
        return value;
    }

    private void requireFencingToken(String projectId, long fencingToken) {
        long current = projectFencingVersions.getOrDefault(projectId, 0L);
        if (fencingToken <= 0 || fencingToken < current) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Stale resource fencing token");
        }
        projectFencingVersions.put(projectId, fencingToken);
    }

    public Map<String, Map<String, Object>> flows() { return flows; }
}
