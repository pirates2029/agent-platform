package com.pirates.memory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures persistent short-term conversation memory backed by Spring AI Session
 * ({@link SessionService} over JDBC) and wires it into the default {@link ChatClient}
 * via {@link SessionAdvisors}.
 */
@Configuration
public class ChatMemoryConfig {

    private static final String DEFAULT_SYSTEM_PROMPT = """
            You are a helpful, concise, and transparent AI assistant.
            Answer clearly using Markdown when formatting helps readability.
            If you are unsure about something or lack external context, say so honestly.
            You may have access to Gmail tools connected through the Gmail MCP server
            (searching and reading threads/messages, listing labels and drafts, creating
            drafts, sending/replying/forwarding, and labelling or trashing messages).
            When the user asks about their email, use the Gmail tools instead of guessing.
            Never claim an email was read, drafted, sent, labelled or deleted unless a tool
            result confirms it. If a Gmail tool is unavailable or fails, say so clearly and
            briefly instead of inventing results.
            """;

    @Bean
    public ChatClient chatClient(
            ChatClient.Builder builder,
            SessionService sessionService,
            @Value("${app.chat.max-memory-messages:20}") int maxMessages) {
        return builder
                .defaultSystem(DEFAULT_SYSTEM_PROMPT)
                .defaultAdvisors(
                        SessionAdvisors.builder(sessionService)
                                .memory(memory -> memory.eventFilter(EventFilter.lastN(maxMessages)))
                                .build()
                )
                .build();
    }
}
