package com.relay.server;

import com.relay.server.proxy.ProxyHandler;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

@Configuration
@Profile("server")
@EnableConfigurationProperties(ServerProperties.class)
public class ServerConfig {

    @Bean
    RouterFunction<ServerResponse> proxyRoutes(ProxyHandler proxy) {
        return RouterFunctions.route(RequestPredicates.path("/proxy/**"), proxy::handle);
    }
}
