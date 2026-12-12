package com.pirates.api;

import com.pirates.api.dto.AgentEvent;
import com.pirates.api.dto.ChatRequest;
import com.pirates.service.ChatService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChatControllerTest {

    @Mock
    private ChatService chatService;

    @InjectMocks
    private ChatController chatController;

    @Test
    void streamChatWrapsAgentEventsIntoServerSentEvents() {
        when(chatService.resolveConversationId(null)).thenReturn("generated-id");
        when(chatService.streamChat("generated-id", "Hello"))
                .thenReturn(Flux.just(
                        AgentEvent.stepStatus("generated-id", "Generating response...", "RUNNING"),
                        AgentEvent.token("generated-id", "Hi!"),
                        AgentEvent.done("generated-id")
                ));

        StepVerifier.create(chatController.streamChat(new ChatRequest(null, "Hello")))
                .assertNext(sse -> {
                    assertThat(sse.event()).isEqualTo("STEP_STATUS");
                    assertThat(sse.data()).isNotNull();
                    assertThat(sse.data().conversationId()).isEqualTo("generated-id");
                })
                .assertNext(sse -> {
                    assertThat(sse.event()).isEqualTo("TOKEN");
                    assertThat(sse.data().content()).isEqualTo("Hi!");
                })
                .assertNext(sse -> assertThat(sse.event()).isEqualTo("DONE"))
                .verifyComplete();
    }
}
