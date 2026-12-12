package com.pirates.gmail;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.client.webflux.transport.WebClientStreamableHttpTransport;
import org.springframework.ai.mcp.customizer.McpClientCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;

/**
 * Wires the Gmail remote MCP server into Spring AI's auto-configured MCP client.
 *
 * <p>The connection itself is declared in {@code application.properties} under
 * {@code spring.ai.mcp.client.streamable-http.connections.gmail}
 * (Streamable HTTP to {@code https://gmailmcp.googleapis.com/mcp/v1}). These customizers
 * add what declarative properties cannot express:
 * <ul>
 *   <li>OAuth bearer authentication with refresh-on-401 ({@link GmailAuthFilter}).</li>
 *   <li>No connection on startup — the handshake is deferred to the first chat turn so a
 *       missing/expired token never prevents the application (or plain chat) from starting.</li>
 *   <li>Form-elicitation handling: Gmail may ask the client to confirm sensitive actions
 *       (e.g. send) via MCP elicitation. Until the interactive approval flow exists
 *       ({@code APPROVAL_REQUIRED} events), elicitations are DECLINEd, the tool call fails
 *       safely, and the model explains that confirmation is unavailable.</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(GmailProperties.class)
public class GmailMcpConfig {

    private static final Logger log = LoggerFactory.getLogger(GmailMcpConfig.class);
    static final String GMAIL_CONNECTION = "gmail";

    @Bean
    public McpClientCustomizer<WebClientStreamableHttpTransport.Builder> gmailTransportCustomizer(
            GmailProperties properties, GmailAuthFilter authFilter) {
        return (connectionName, builder) -> {
            if (!GMAIL_CONNECTION.equals(connectionName)) {
                return;
            }
            if (!properties.isEnabled()) {
                log.debug("Gmail MCP transport customizer skipped: app.gmail.enabled=false");
                return;
            }
            // NOTE: WebClientStreamableHttpTransport.Builder exposes no getter for the
            // builder Spring AI prepared, so replace it wholesale and re-apply the
            // base URL + endpoint from GmailProperties (single source of truth).
            builder.webClientBuilder(WebClient.builder()
                    .baseUrl(properties.mcpBaseUrl())
                    .filter(authFilter));
            builder.endpoint(properties.mcpEndpoint());
            builder.openConnectionOnStartup(false);
            log.debug("Configured Gmail MCP transport baseUrl={} endpoint={} openConnectionOnStartup=false",
                    properties.mcpBaseUrl(), properties.mcpEndpoint());
        };
    }

    @Bean
    public McpClientCustomizer<McpClient.SyncSpec> gmailSyncClientCustomizer(GmailProperties properties) {
        return (connectionName, spec) -> {
            if (!GMAIL_CONNECTION.equals(connectionName)) {
                return;
            }
            spec.initializationTimeout(Duration.ofSeconds(10));
            spec.requestTimeout(Duration.ofSeconds(30));
            spec.elicitation(request -> {
                log.warn("Gmail MCP elicitation declined (interactive approval not yet implemented): {}",
                        request == null ? "<null>" : request.message());
                return McpSchema.ElicitResult.builder(McpSchema.ElicitResult.Action.DECLINE).build();
            });
            log.debug("Configured Gmail MCP sync client initializationTimeout=10s requestTimeout=30s elicitation=DECLINE");
        };
    }
}
