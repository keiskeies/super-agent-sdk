package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.ConfigLoader;
import top.keiskei.superagent.sdk.core.SdkConfig;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@ConfigurationProperties(prefix = "super-agent", ignoreUnknownFields = false)
public class SuperAgentProperties extends SdkConfig {
    private final List<Map<String, Object>> overlays = new ArrayList<>();
    private SdkConfig effective;
    private EventDeliveryConfig eventDelivery = new EventDeliveryConfig();

    // Programmatic overlays are compiled as SdkConfig and cannot contain Spring-only worker settings.
    @JsonIgnore
    public EventDeliveryConfig getEventDelivery() { return eventDelivery; }
    public void setEventDelivery(EventDeliveryConfig value) { eventDelivery = value == null ? new EventDeliveryConfig() : value; }

    public void applyOverlay(Map<String, Object> overlay) {
        if (overlay == null) throw new IllegalArgumentException("Configuration overlay is required");
        overlays.add(new ObjectMapper().convertValue(overlay, Map.class));
        effective = null;
    }

    public SdkConfig effectiveConfig() {
        if (effective == null) {
            normalizeCommaSeparatedLists();
            ConfigLoader loader = new ConfigLoader();
            SdkConfig config = this;
            for (Map<String, Object> overlay : overlays) config = loader.overlay(config, overlay);
            effective = config;
        }
        return effective;
    }

    private void normalizeCommaSeparatedLists() {
        getApi().getWeb().setAllowedOrigins(splitCommaSeparated(getApi().getWeb().getAllowedOrigins()));
        getApi().getCors().setAllowedOrigins(splitCommaSeparated(getApi().getCors().getAllowedOrigins()));
        getSecurity().getNetwork().setAllowHosts(splitCommaSeparated(getSecurity().getNetwork().getAllowHosts()));
        getSecurity().getNetwork().setAllowCidrs(splitCommaSeparated(getSecurity().getNetwork().getAllowCidrs()));
    }

    private static List<String> splitCommaSeparated(List<String> values) {
        if (values == null || values.stream().noneMatch(value -> value != null && value.indexOf(',') >= 0)) return values;
        List<String> split = new ArrayList<>();
        for (String value : values) {
            if (value == null) {
                split.add(null);
                continue;
            }
            for (String item : value.split(",", -1)) split.add(item.trim());
        }
        return split;
    }

    public static final class EventDeliveryConfig {
        private boolean enabled = true;
        @DurationUnit(ChronoUnit.SECONDS)
        private Duration pollInterval = Duration.ofSeconds(1);
        private int batchSize = 100;
        @DurationUnit(ChronoUnit.SECONDS)
        private Duration leaseDuration = Duration.ofSeconds(30);

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public Duration getPollInterval() { return pollInterval; }
        public void setPollInterval(Duration value) { pollInterval = value; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int value) { batchSize = value; }
        public Duration getLeaseDuration() { return leaseDuration; }
        public void setLeaseDuration(Duration value) { leaseDuration = value; }
    }
}
