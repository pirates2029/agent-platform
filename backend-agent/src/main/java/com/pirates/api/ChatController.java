package com.pirates.api;

import com.pirates.api.dto.AgentEvent;
import com.pirates.api.dto.ChatMessageDto;
import com.pirates.api.dto.ChatRequest;
import com.pirates.service.ChatService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * WebFlux REST + SSE endpoints for streaming chat and managing conversation memory.
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> streamChat(@Valid @RequestBody ChatRequest request) {
        String conversationId = chatService.resolveConversationId(request.conversationId());
        log.debug("Received chat stream request conversationId={} messageLength={}",
                conversationId, request.message() == null ? 0 : request.message().length());
        return chatService.streamChat(conversationId, request.message())
                .map(event -> ServerSentEvent.<AgentEvent>builder()
                        .event(event.type().name())
                        .data(event)
                        .build());
    }

    @GetMapping("/conversations/{conversationId}/messages")
    public Mono<List<ChatMessageDto>> getConversationMessages(@PathVariable String conversationId) {
        log.debug("Received fetch-history request conversationId={}", conversationId);
        return chatService.getHistory(conversationId);
    }

    @DeleteMapping("/conversations/{conversationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> clearConversation(@PathVariable String conversationId) {
        log.debug("Received clear-conversation request conversationId={}", conversationId);
        return chatService.clearHistory(conversationId);
    }
}
