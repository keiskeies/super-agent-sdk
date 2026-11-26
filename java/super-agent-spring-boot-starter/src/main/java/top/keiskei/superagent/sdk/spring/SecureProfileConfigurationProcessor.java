package top.keiskei.superagent.sdk.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

import top.keiskei.superagent.sdk.core.ConfigLoader;
import top.keiskei.superagent.sdk.core.SdkConfig;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.Ordered;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class SecureProfileConfigurationProcessor implements BeanFactoryPostProcessor, EnvironmentAware, Ordered {
    private ConfigurableEnvironment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = (ConfigurableEnvironment) environment;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        environment.getPropertySources().remove("super-agent-secure-profiles");
        List<String> profiles = List.of(environment.getActiveProfiles());
        List<PropertySource<?>> sources = new ArrayList<>();
        environment.getPropertySources().forEach(sources::add);
        ConfigLoader loader = new ConfigLoader(environment.getClass().getClassLoader());
        SdkConfig effective = null;
        for (int index = sources.size() - 1; index >= 0; index--) {
            PropertySource<?> source = original(sources.get(index));
            if (!applies(source, profiles)) continue;
            Map<String, Object> properties = new LinkedHashMap<>();
            for (String name : propertyNames(source)) {
                if (name.startsWith("super-agent.") || name.equals("super-agent")) {
                    properties.put(name, source.getProperty(name));
                }
            }
            if (properties.isEmpty()) continue;
            Binder binder = new Binder(new MapConfigurationPropertySource(properties));
            Map<String, Object> values = binder.bind("super-agent", Bindable.of(Map.class)).orElse(null);
            if (values != null) effective = loader.overlay(effective, (Map<String, Object>) normalizeLists(values));
        }
        if (effective != null) {
            sources.stream().filter(source -> !(source instanceof SecurePropertySource))
                    .filter(source -> java.util.Arrays.stream(propertyNames(original(source)))
                            .anyMatch(name -> name.startsWith("super-agent.") || name.equals("super-agent")))
                    .forEach(source -> environment.getPropertySources().replace(source.getName(), new SecurePropertySource(source)));
            Map<String, Object> flattened = new LinkedHashMap<>();
            Map<String, Object> effectiveMap = new ObjectMapper().findAndRegisterModules()
                    .setPropertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE)
                    .convertValue(effective, Map.class);
            flatten(mutable(effectiveMap), "super-agent", flattened);
            environment.getPropertySources().addFirst(new MapPropertySource("super-agent-secure-profiles", flattened));
        }
    }

    private PropertySource<?> original(PropertySource<?> source) {
        return source instanceof SecurePropertySource secure ? secure.delegate : source;
    }

    private static final class SecurePropertySource extends EnumerablePropertySource<Object> {
        private final PropertySource<?> delegate;

        private SecurePropertySource(PropertySource<?> delegate) {
            super(delegate.getName(), delegate);
            this.delegate = delegate;
        }

        @Override
        public String[] getPropertyNames() {
            return java.util.Arrays.stream(delegate instanceof EnumerablePropertySource<?> enumerable
                            ? enumerable.getPropertyNames()
                            : delegate.getSource() instanceof Map<?, ?> map
                            ? map.keySet().stream().map(String::valueOf).toArray(String[]::new)
                            : new String[0])
                    .filter(name -> !name.startsWith("super-agent.") && !name.equals("super-agent"))
                    .toArray(String[]::new);
        }

        @Override
        public Object getProperty(String name) {
            return name.startsWith("super-agent.") || name.equals("super-agent") ? null : delegate.getProperty(name);
        }
    }

    @SuppressWarnings("unchecked")
    private Object normalizeLists(Object value) {
        return normalizeLists(value, "");
    }

    @SuppressWarnings("unchecked")
    private Object normalizeLists(Object value, String path) {
        if (value instanceof List<?> list) {
            return list.stream().map(item -> normalizeLists(item, path)).toList();
        }
        if (!(value instanceof Map<?, ?> map)) return value;
        if (isListPath(path) && map.keySet().stream().allMatch(key -> String.valueOf(key).matches("[0-9]+"))) {
            List<Object> result = new ArrayList<>();
            map.entrySet().stream().sorted(java.util.Comparator.comparingInt(entry -> Integer.parseInt(String.valueOf(entry.getKey()))))
                    .forEach(entry -> {
                        if (Integer.parseInt(String.valueOf(entry.getKey())) != result.size()) {
                            throw new IllegalArgumentException("Sparse configuration list at " + path);
                        }
                        result.add(normalizeLists(entry.getValue(), path));
                    });
            return result;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), normalizeLists(item, child(path, String.valueOf(key)))));
        return result;
    }

    private boolean isListPath(String path) {
        String key = path.substring(path.lastIndexOf('.') + 1);
        if (java.util.Set.of("options", "subagents", "files", "allow", "deny", "memory-scope", "rules", "tools",
                "allow-hosts", "allow-cidrs", "allowed-ports", "allowed-tools", "args", "precedence", "context",
                "allowed-origins", "allow-origins", "default-roles", "algorithms", "headers", "features").contains(key)) return true;
        return path.startsWith("agents.") || path.startsWith("subagents.")
                ? java.util.Set.of("powers", "skills", "mcps").contains(key) : path.startsWith("failover.routes.");
    }

    private String child(String path, String key) {
        return path.isEmpty() ? key : path + "." + key;
    }

    private String[] propertyNames(PropertySource<?> source) {
        if (source instanceof org.springframework.core.env.EnumerablePropertySource<?> enumerable) {
            return enumerable.getPropertyNames();
        }
        if (source.getSource() instanceof Map<?, ?> map) return map.keySet().stream().map(String::valueOf).toArray(String[]::new);
        return new String[0];
    }

    private boolean applies(PropertySource<?> source, List<String> profiles) {
        String name = source.getName();
        if (!name.startsWith("Config resource")) return true;
        for (String profile : profiles) {
            if (name.contains("application-" + profile + ".") || name.contains("application-" + profile + "]")) return true;
        }
        return name.contains("application.") || name.contains("application]");
    }

    @SuppressWarnings("unchecked")
    private Object mutable(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put(String.valueOf(key), mutable(item)));
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            list.forEach(item -> result.add(mutable(item)));
            return result;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private void flatten(Object value, String path, Map<String, Object> target) {
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) target.put(path, mutable(Map.of()));
            map.forEach((key, item) -> flatten(item, path + "." + key, target));
            return;
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) target.put(path, new ArrayList<>());
            for (int index = 0; index < list.size(); index++) flatten(list.get(index), path + "[" + index + "]", target);
            return;
        }
        if (value == null) return;
        target.put(path, value);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
