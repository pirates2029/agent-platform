package com.pirates.service;

import com.pirates.api.dto.AgentEvent;
import com.pirates.api.dto.ChatMessageDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.UUID;

/**
 * Coordinates streaming LLM responses and JDBC-backed conversation history.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ChatClient chatClient;
    private final SessionService sessionService;

    public ChatService(ChatClient chatClient, SessionService sessionService) {
        this.chatClient = chatClient;
        this.sessionService = sessionService;
    }

    public String resolveConversationId(String requestedId) {
        return StringUtils.hasText(requestedId) ? requestedId.trim() : UUID.randomUUID().toString();
    }

    /**
     * Streams a chat turn as typed {@link AgentEvent} items.
     * Blocking JDBC memory operations are kept off Netty event-loop threads via boundedElastic.
     */
    public Flux<AgentEvent> streamChat(String conversationId, String userMessage) {
        Flux<AgentEvent> startStep = Flux.just(
                AgentEvent.stepStatus(conversationId, "Generating response...", "RUNNING")
        );

        Flux<AgentEvent> tokenStream = Flux.defer(() -> chatClient.prompt()
                        .user(userMessage)
                        .advisors(SessionAdvisors.session(conversationId))
                        .stream()
                        .content())
                .filter(StringUtils::hasLength)
                .map(token -> AgentEvent.token(conversationId, token));

        Flux<AgentEvent> completionEvents = Flux.just(
                AgentEvent.stepStatus(conversationId, "Response complete", "DONE"),
                AgentEvent.done(conversationId)
        );

        return startStep
                .concatWith(tokenStream)
                .concatWith(completionEvents)
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(ex -> {
                    log.error("Streaming error for conversationId={}", conversationId, ex);
                    String message = ex.getMessage() != null ? ex.getMessage() : "Unexpected streaming error";
                    return Flux.just(
                            AgentEvent.stepStatus(conversationId, "Generation failed", "FAILED"),
                            AgentEvent.error(conversationId, message)
                    );
                });
    }

    /**
     * Loads persisted messages for the given conversationId on a worker thread.
     */
    public Mono<List<ChatMessageDto>> getHistory(String conversationId) {
        return Mono.fromCallable(() -> sessionService.getMessages(conversationId).stream()
                        .map(this::toDto)
                        .toList())
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Clears persisted messages for the given conversationId on a worker thread.
     */
    public Mono<Void> clearHistory(String conversationId) {
        return Mono.fromRunnable(() -> sessionService.delete(conversationId))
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
