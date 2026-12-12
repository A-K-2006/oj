package com.onlinejudge.common.logging;

import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class JsonLogEncodingTest {

    @Test
    void mdcTraceIdAppearsInJsonOutput() throws Exception {
        LogstashEncoder encoder = new LogstashEncoder();
        encoder.start();
        try {
            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            LoggingEvent event = new LoggingEvent("com.onlinejudge.Test",
                    context.getLogger("json-test"), Level.INFO, "judging {}", null, new Object[]{"submission-1"});
            event.setMDCPropertyMap(Map.of("traceId", "trace-abc-123"));

            JsonNode node = new ObjectMapper().readTree(encoder.encode(event));
            assertThat(node.get("traceId").asText()).isEqualTo("trace-abc-123");
            assertThat(node.get("message").asText()).isEqualTo("judging submission-1");
            assertThat(node.get("level").asText()).isEqualTo("INFO");
        } finally {
            encoder.stop();
        }
    }
}
