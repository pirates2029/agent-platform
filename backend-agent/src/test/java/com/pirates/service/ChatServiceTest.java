package com.pirates.service;

import com.pirates.api.dto.AgentEvent;
import com.pirates.api.dto.ChatMessageDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.SessionService;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChatServiceTest {

    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    private ChatClient chatClient;

    @Mock
    private SessionService sessionService;

    private ChatService chatService;

    @BeforeEach
    void setUp() {
        chatService = new ChatService(chatClient, sessionService);
    }

    @Test
    void resolveConversationIdGeneratesUuidWhenBlank() {
        String generated = chatService.resolveConversationId("  ");
        assertThat(generated).isNotBlank();
        assertThat(chatService.resolveConversationId("conv-123")).isEqualTo("conv-123");
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamChatEmitsStatusTokensAndDoneEvents() {
        when(chatClient.prompt()
                .user(anyString())
                .advisors(any(Consumer.class))
                .stream()
                .content())
                .thenReturn(Flux.just("Hello", " ", "world!"));

        StepVerifier.create(chatService.streamChat("conv-1", "Hi"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "RUNNING");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOKEN);
                    assertThat(event.content()).isEqualTo("Hello");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOKEN);
                    assertThat(event.content()).isEqualTo(" ");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOKEN);
                    assertThat(event.content()).isEqualTo("world!");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "DONE");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.DONE);
                    assertThat(event.conversationId()).isEqualTo("conv-1");
                })
                .verifyComplete();
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamChatEmitsErrorEventOnModelFailure() {
        when(chatClient.prompt()
                .user(anyString())
                .advisors(any(Consumer.class))
                .stream()
                .content())
                .thenReturn(Flux.error(new IllegalStateException("API key missing")));

        StepVerifier.create(chatService.streamChat("conv-err", "Hi"))
                .expectNextMatches(e -> e.type() == AgentEvent.EventType.STEP_STATUS)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "FAILED");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.ERROR);
                    assertThat(event.content()).contains("API key missing");
                })
                .verifyComplete();
    }

    @Test
    void getHistoryMapsStoredMessagesToDtos() {
        when(sessionService.getMessages("conv-2")).thenReturn(List.of(
                new UserMessage("What is Spring AI?"),
                new AssistantMessage("It is an AI framework for Spring.")
        ));

        StepVerifier.create(chatService.getHistory("conv-2"))
                .assertNext(messages -> assertThat(messages).containsExactly(
                        new ChatMessageDto("user", "What is Spring AI?"),
                        new ChatMessageDto("assistant", "It is an AI framework for Spring.")
                ))
                .verifyComplete();
    }

    @Test
    void clearHistoryDelegatesToSessionService() {
        StepVerifier.create(chatService.clearHistory("conv-3"))
                .verifyComplete();

        verify(sessionService).delete("conv-3");
    }
}
