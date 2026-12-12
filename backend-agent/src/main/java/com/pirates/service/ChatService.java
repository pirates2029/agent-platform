package com.pirates.service;

import com.pirates.api.dto.AgentEvent;
import com.pirates.api.dto.ChatMessageDto;
import com.pirates.gmail.GmailProperties;
import com.pirates.gmail.GmailTokenService;
import com.pirates.gmail.ToolEventEmittingCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates streaming LLM responses and JDBC-backed conversation history.
 *
 * <p>When Gmail is connected, the auto-configured MCP tool callbacks are attached to each
 * prompt (wrapped so executions surface in the SSE stream as {@code TOOL_CALL} /
 * {@code TOOL_RESULT} events) and merged with the token stream. Gmail problems never fail
 * the chat turn: they degrade to a {@code STEP_STATUS} warning and a plain-text answer.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ChatClient chatClient;
    private final SessionService sessionService;
    private final ObjectProvider<SyncMcpToolCallbackProvider> mcpToolCallbackProvider;
    private final GmailTokenService gmailTokenService;
    private final GmailProperties gmailProperties;

    public ChatService(ChatClient chatClient,
                       SessionService sessionService,
                       ObjectProvider<SyncMcpToolCallbackProvider> mcpToolCallbackProvider,
                       GmailTokenService gmailTokenService,
                       GmailProperties gmailProperties) {
        this.chatClient = chatClient;
        this.sessionService = sessionService;
        this.mcpToolCallbackProvider = mcpToolCallbackProvider;
        this.gmailTokenService = gmailTokenService;
        this.gmailProperties = gmailProperties;
    }

    public String resolveConversationId(String requestedId) {
        return StringUtils.hasText(requestedId) ? requestedId.trim() : UUID.randomUUID().toString();
    }

    /**
     * Streams a chat turn as typed {@link AgentEvent} items.
     * Blocking JDBC memory operations are kept off Netty event-loop threads via boundedElastic.
     *
     * <p>Stream layout: {@code STEP_STATUS(RUNNING)} → optional Gmail readiness
     * {@code STEP_STATUS} → interleaved {@code TOOL_CALL}/{@code TOOL_RESULT}/{@code TOKEN}
     * → {@code STEP_STATUS(DONE)} → {@code DONE}.
     */
    public Flux<AgentEvent> streamChat(String conversationId, String userMessage) {
        log.debug("Chat turn started conversationId={} messageLength={} gmailEnabled={}",
                conversationId, userMessage == null ? 0 : userMessage.length(),
                gmailProperties != null && gmailProperties.isEnabled());
        Sinks.Many<AgentEvent> toolEvents = Sinks.many().unicast().onBackpressureBuffer();
        AtomicReference<List<ToolCallback>> resolvedTools = new AtomicReference<>(List.of());

        Flux<AgentEvent> startStep = Flux.just(
                AgentEvent.stepStatus(conversationId, "Generating response...", "RUNNING")
        );

        // Deferred so the (blocking) Gmail token/tool lookup runs on boundedElastic at
        // subscription time, after the RUNNING step, and feeds the reference below.
        Flux<AgentEvent> gmailPreparation = Flux.defer(() -> {
            GmailResolution resolution = resolveGmailTools(conversationId, toolEvents);
            resolvedTools.set(resolution.tools());
            return Flux.fromIterable(resolution.statusEvents());
        });

        Flux<AgentEvent> tokenStream = Flux.defer(() -> chatClient.prompt()
                        .user(userMessage)
                        .advisors(SessionAdvisors.session(conversationId))
                        // tools(Object...) is the Spring AI 2.x replacement for the
                        // deprecated-for-removal toolCallbacks(...) overloads; it accepts
                        // ToolCallback instances directly.
                        .tools(resolvedTools.get().toArray())
                        .stream()
                        .content())
                .filter(StringUtils::hasLength)
                .map(token -> AgentEvent.token(conversationId, token))
                .doOnComplete(() -> log.debug(
                        "Chat turn completed conversationId={} gmailToolsAttached={}",
                        conversationId, resolvedTools.get().size()))
                // Complete the tool-event sink when the model stream ends (or fails) so the
                // merged flux can terminate/completion above and error handling below.
                .doFinally(signal -> toolEvents.tryEmitComplete());

        Flux<AgentEvent> mergedStream = Flux.merge(tokenStream, toolEvents.asFlux());

        Flux<AgentEvent> completionEvents = Flux.just(
                AgentEvent.stepStatus(conversationId, "Response complete", "DONE"),
                AgentEvent.done(conversationId)
        );

        return startStep
                .concatWith(gmailPreparation)
                .concatWith(mergedStream)
                .concatWith(completionEvents)
                .subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> toolEvents.tryEmitComplete())
                .onErrorResume(ex -> {
                    log.error("Streaming error for conversationId={}", conversationId, ex);
                    String message = ex.getMessage() != null ? ex.getMessage() : "Unexpected streaming error";
                    return Flux.just(
                            AgentEvent.stepStatus(conversationId, "Generation failed", "FAILED"),
                            AgentEvent.error(conversationId, message)
                    );
                });
    }

    private record GmailResolution(List<ToolCallback> tools, List<AgentEvent> statusEvents) {
    }

    /**
     * Resolves the Gmail MCP tools for this turn. Runs on subscription (boundedElastic):
     * performs the JDBC token check and, on first use, the MCP {@code tools/list} handshake.
     * Any failure is reported as a {@code STEP_STATUS(UNAVAILABLE)} event with no tools.
     */
    private GmailResolution resolveGmailTools(String conversationId, Sinks.Many<AgentEvent> toolEvents) {
        if (gmailProperties == null || !gmailProperties.isEnabled()) {
            log.debug("Gmail MCP disabled (app.gmail.enabled=false); continuing without email tools");
            return new GmailResolution(List.of(), List.of());
        }
        SyncMcpToolCallbackProvider provider = mcpToolCallbackProvider == null
                ? null : mcpToolCallbackProvider.getIfAvailable();
        if (provider == null) {
            log.debug("Gmail MCP tool provider bean unavailable (MCP client disabled?)");
            return unavailable(conversationId, "Gmail MCP client is not available");
        }
        try {
            if (gmailTokenService == null || !gmailTokenService.isConnected()) {
                log.debug("Gmail not connected for conversation {}; continuing without email tools", conversationId);
                return unavailable(conversationId,
                        "Gmail is not connected. Visit GET /api/oauth/gmail/authorize to connect your account.");
            }
            ToolCallback[] callbacks = provider.getToolCallbacks();
            if (callbacks == null || callbacks.length == 0) {
                log.warn("Gmail MCP server returned no tools for conversation {}", conversationId);
                return unavailable(conversationId, "Gmail MCP server returned no tools");
            }
            List<ToolCallback> wrapped = new ArrayList<>(callbacks.length);
            List<String> toolNames = new ArrayList<>(callbacks.length);
            for (ToolCallback callback : callbacks) {
                String name = callback.getToolDefinition().name();
                toolNames.add(name);
                wrapped.add(new ToolEventEmittingCallback(callback, conversationId, toolEvents));
            }
            log.debug("Resolved Gmail MCP tools for conversation {}: {}", conversationId, toolNames);
            AgentEvent ready = AgentEvent.stepStatus(
                    conversationId, "Gmail tools ready (" + toolNames.size() + " tools)", "READY",
                    Map.of("tools", toolNames));
            return new GmailResolution(List.copyOf(wrapped), List.of(ready));
        } catch (Exception ex) {
            // Note: MCP transport exception messages can embed entire (huge) server
            // responses, e.g. Gmail's tools/list payload on a 401. Never put those
            // unbounded messages into logs at WARN or into the SSE stream.
            String summary = summarize(ex.getMessage());
            log.warn("Gmail MCP tools unavailable for conversation {}: {}", conversationId, summary);
            if (log.isDebugEnabled()) {
                log.debug("Gmail MCP resolution failure", ex);
            }
            return unavailable(conversationId, "Gmail MCP unavailable: " + summary);
        }
    }

    private static String summarize(String message) {
        if (message == null || message.isBlank()) {
            return "unknown error";
        }
        String firstLine = message.lines().findFirst().orElse(message).strip();
        // The MCP transport wraps Google's HTTP error responses (whose bodies may still
        // contain the full tools/list payload) in a misleading "Can't parse the
        // jsonResponse" error. Translate it into the actionable diagnosis instead of
        // showing the dump. (GmailAuthFilter normally surfaces the real status itself;
        // this is the safety net for error paths it does not intercept, e.g. 404.)
        if (firstLine.contains("Can't parse the jsonResponse")) {
            return "Gmail MCP server returned an HTTP error while listing tools "
                    + "(see server log for the exact status) — check token validity, granted scopes, "
                    + "and that gmailmcp.googleapis.com is enabled; then disconnect and reconnect Gmail";
        }
        return firstLine.length() <= 200 ? firstLine : firstLine.substring(0, 200) + "…";
    }

    private static GmailResolution unavailable(String conversationId, String message) {
        return new GmailResolution(List.of(), List.of(
                AgentEvent.stepStatus(conversationId, message, "UNAVAILABLE")));
    }

    /**
     * Loads persisted messages for the given conversationId on a worker thread.
     */
    public Mono<List<ChatMessageDto>> getHistory(String conversationId) {
        return Mono.fromCallable(() -> {
                    List<ChatMessageDto> messages = sessionService.getMessages(conversationId).stream()
                            .map(this::toDto)
                            .toList();
                    log.debug("Loaded {} history messages for conversationId={}", messages.size(), conversationId);
                    return messages;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Clears persisted messages for the given conversationId on a worker thread.
     */
    public Mono<Void> clearHistory(String conversationId) {
        return Mono.fromRunnable(() -> {
                    log.debug("Clearing conversation history conversationId={}", conversationId);
                    sessionService.delete(conversationId);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    private ChatMessageDto toDto(Message message) {
        return new ChatMessageDto(
                message.getMessageType().getValue(),
                message.getText() != null ? message.getText() : ""
        );
    }

}
