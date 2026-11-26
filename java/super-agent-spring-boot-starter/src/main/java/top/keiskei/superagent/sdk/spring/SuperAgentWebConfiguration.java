package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.SdkConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.LinkedHashSet;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication
@ConditionalOnProperty(prefix = "super-agent.api", name = "enabled", havingValue = "true", matchIfMissing = true)
class SuperAgentWebConfiguration implements WebMvcConfigurer {
    private final SuperAgentProperties properties;

    SuperAgentWebConfiguration(SuperAgentProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.ApiConfig api = config.getApi();
        List<String> origins = allowedOrigins(config);
        if (origins.isEmpty()) return;
        registry.addMapping(api.getBasePath().replaceAll("/+$", "") + "/**")
                .allowedOrigins(origins.toArray(String[]::new))
                .allowedMethods(api.getCors().getAllowedMethods().toArray(String[]::new))
                .allowedHeaders(allowedHeaders(config).toArray(String[]::new))
                .allowCredentials(api.getCors().isAllowCredentials())
                .maxAge(api.getCors().getMaxAge());
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        SdkConfig.ApiConfig api = properties.effectiveConfig().getApi();
        if (!api.getWeb().isEnabled()) return;
        String path = api.getWeb().getPath().replaceAll("/+$", "") + "/**";
        registry.addResourceHandler(path)
                .addResourceLocations("classpath:/META-INF/super-agent/web/")
                .setCachePeriod(0);
    }

    static List<String> allowedHeaders(SdkConfig config) {
        LinkedHashSet<String> headers = new LinkedHashSet<>(config.getApi().getCors().getAllowedHeaders());
        if (!config.getIntegration().isEnabled()) return List.copyOf(headers);
        SdkConfig.ClientConfig client = config.getIntegration().getClient();
        SdkConfig.SendBinding tokenSend = client.getAuth().getToken().getSend();
        if (tokenSend != null && "header".equalsIgnoreCase(tokenSend.getIn()) && tokenSend.getName() != null) {
            headers.add(tokenSend.getName());
        }
        if (client.getAuth().getEmbed().getAccessTokenHeader() != null) {
            headers.add(client.getAuth().getEmbed().getAccessTokenHeader());
        }
        SdkConfig.RefreshConfig refresh = client.getAuth().getRefresh();
        refresh.getHeaders().keySet().forEach(headers::add);
        if (client.getRequest().getCsrf().isEnabled()) {
            headers.add(client.getRequest().getCsrf().getHeader());
        }
        Object raw = client.getHeaders();
        if (raw instanceof java.util.Map<?, ?> map) {
            map.keySet().forEach(name -> headers.add(String.valueOf(name)));
        } else if (raw instanceof java.util.List<?> list) {
            for (Object item : list) {
                if (item instanceof SdkConfig.HeaderBinding binding && binding.getName() != null) {
                    headers.add(binding.getName());
                }
            }
        }
        return List.copyOf(headers);
    }

    static List<String> allowedOrigins(SdkConfig config) {
        SdkConfig.ApiConfig api = config.getApi();
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        api.getCors().getAllowedOrigins().forEach(origin -> origins.add(EmbedSessionService.normalizeOrigin(origin)));
        if (api.getWeb().isEnabled()) {
            api.getWeb().getAllowedOrigins().forEach(origin -> origins.add(EmbedSessionService.normalizeOrigin(origin)));
        }
        if (config.getIntegration().isEnabled()) {
            config.getIntegration().getServer().getClientConfig().getAllowOrigins()
                    .forEach(origin -> origins.add(EmbedSessionService.normalizeOrigin(origin)));
            config.getIntegration().getClient().getAuth().getRefresh().getAllowOrigins()
                    .forEach(origin -> origins.add(EmbedSessionService.normalizeOrigin(origin)));
        }
        return List.copyOf(origins);
    }
}
