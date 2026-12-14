package in.mob_369.gatekeeper.gateway.event;

import in.mob_369.gatekeeper.gateway.service.GatewayConfigurationLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class ConfigurationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(ConfigurationEventConsumer.class);
    private final GatewayConfigurationLoader configurationLoader;

    public ConfigurationEventConsumer(GatewayConfigurationLoader configurationLoader) {
        this.configurationLoader = configurationLoader;
    }

    @KafkaListener(topics = "${gateway.kafka.configuration-topic}",
            groupId = "${gateway.kafka.configuration-group}")
    public void configurationChanged(String event) {
        log.info("Gateway configuration notification received: {}", event);

        configurationLoader.refresh();

        log.info("Gateway configuration updated: {}", event);
    }
}
