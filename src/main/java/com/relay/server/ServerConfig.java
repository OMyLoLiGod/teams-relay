package com.relay.server;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile("server")
@EnableConfigurationProperties(ServerProperties.class)
public class ServerConfig {
}
