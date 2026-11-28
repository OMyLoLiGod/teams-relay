package com.relay.agent;

import com.relay.agent.sink.LogSink;
import com.relay.agent.sink.MessageSink;
import com.relay.agent.sink.OneDriveSink;
import com.relay.agent.sink.WebhookSink;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile("agent")
@EnableConfigurationProperties(AgentProperties.class)
public class AgentConfig {

    @Bean
    MessageSink messageSink(AgentProperties props) {
        AgentProperties.Sink sink = props.getSink();
        return switch (sink.getType().toLowerCase()) {
            case "onedrive" -> new OneDriveSink(sink.getOnedrive());
            case "webhook" -> new WebhookSink(sink.getWebhook());
            case "log" -> new LogSink();
            default -> throw new IllegalStateException(
                    "relay.agent.sink.type must be onedrive | webhook | log, got '" + sink.getType() + "'");
        };
    }
}
