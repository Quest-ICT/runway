package mx.quest.runway.api;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jetty.ConfigurableJettyWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the admin API's transport: the {@code runway.api.*} settings and the loopback listener. A malformed or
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
}
