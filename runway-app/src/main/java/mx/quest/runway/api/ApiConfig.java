package mx.quest.runway.api;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.jetty.ConfigurableJettyWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Wires the admin API's transport: the {@code runway.api.*} settings, the loopback listener, and what every call is held
 * to before its handler runs ({@link StrictBody}, {@link NoDryRunInterceptor}). A malformed or
 * non-loopback {@code runway.api.listen}, or an upload cap below 1, fails startup here, before any connector opens.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RunwayApiProperties.class)
public class ApiConfig {

    @Bean
    public ApiListener apiListener(RunwayApiProperties properties) {
        properties.getMaxUploadBytes().validate();
        return new ApiListener(properties.listenAddress());
    }

    @Bean
    public WebServerFactoryCustomizer<ConfigurableJettyWebServerFactory> apiListenerJettyCustomizer(
            ApiListener listener) {
        return factory -> factory.addServerCustomizers(listener::install);
    }

    @Bean
    public JsonMapperBuilderCustomizer strictBodies() {
        return builder -> builder.addHandler(new StrictBodyHandler());
    }

    @Bean
    public WebMvcConfigurer noDryRunUnlessOffered() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new NoDryRunInterceptor());
            }
        };
    }
}
