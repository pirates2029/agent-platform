package com.pirates.service;

import com.pirates.api.dto.AgentEvent;
import com.pirates.api.dto.ChatMessageDto;
import com.pirates.gmail.GmailProperties;
import com.pirates.gmail.GmailTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.mockito.junit.jupiter.MockitoSettings;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ChatServiceTest {

    @Mock
    private ChatClient chatClient;

    @Mock
    private SessionService sessionService;

    @Mock
    private ObjectProvider<SyncMcpToolCallbackProvider> mcpToolCallbackProvider;

    @Mock
    private GmailTokenService gmailTokenService;

    @Mock
    private GmailProperties gmailProperties;

    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.StreamResponseSpec streamSpec;
    private final AtomicReference<List<ToolCallback>> capturedTools = new AtomicReference<>(List.of());

    private ChatService chatService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        capturedTools.set(List.of());
        streamSpec = mock(ChatClient.StreamResponseSpec.class);
        // ChatClientRequestSpec is a fluent interface: every chained method returns
        // the same mock. The custom answer captures tools(...) arguments (the
        // Spring AI 2.x replacement for toolCallbacks(...)) and returns self,
        // except stream(), which returns the dedicated stream mock.
        AtomicReference<ChatClient.ChatClientRequestSpec> self = new AtomicReference<>();
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class, invocation -> {
            String method = invocation.getMethod().getName();
            if (method.equals("tools")) {
                java.util.List<ToolCallback> captured = new java.util.ArrayList<>();
                for (Object arg : invocation.getArguments()) {
                    if (arg instanceof Object[] array) {
                        for (Object element : array) {
                            captured.add((ToolCallback) element);
                        }
                    } else {
                        captured.add((ToolCallback) arg);
                    }
                }
                capturedTools.set(List.copyOf(captured));
                return self.get();
            }
            if (method.equals("stream")) {
                return streamSpec;
            }
            return self.get();
        });
        self.set(requestSpec);

        when(chatClient.prompt()).thenReturn(requestSpec);

        chatService = new ChatService(chatClient, sessionService, mcpToolCallbackProvider,
                gmailTokenService, gmailProperties);
    }

    @Test
    void resolveConversationIdGeneratesUuidWhenBlank() {
        String generated = chatService.resolveConversationId("  ");
        assertThat(generated).isNotBlank();
        assertThat(chatService.resolveConversationId("conv-123")).isEqualTo("conv-123");
    }

    @Test
    void streamChatEmitsStatusTokensAndDoneEvents() {
        // Gmail disabled: no preparation event, no tools attached.
        when(gmailProperties.isEnabled()).thenReturn(false);
        when(streamSpec.content()).thenReturn(Flux.just("Hello", " ", "world!"));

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

        assertThat(capturedTools.get()).isEmpty();
    }

    @Test
    void streamChatEmitsErrorEventOnModelFailure() {
        when(gmailProperties.isEnabled()).thenReturn(false);
        when(streamSpec.content()).thenReturn(Flux.error(new IllegalStateException("API key missing")));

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
    void streamChatWithGmailReadyAttachesToolsAndEmitsToolEvents() {
        when(gmailProperties.isEnabled()).thenReturn(true);
        when(gmailTokenService.isConnected()).thenReturn(true);

        SyncMcpToolCallbackProvider provider = mock(SyncMcpToolCallbackProvider.class);
        ToolCallback gmailSearch = toolCallbackNamed("gmail_search_threads", "{\"threads\":[]}");
        when(provider.getToolCallbacks()).thenReturn(new ToolCallback[]{gmailSearch});
        when(mcpToolCallbackProvider.getIfAvailable()).thenReturn(provider);

        // Simulate the model invoking the (wrapped) tool mid-stream, then answering.
        // The delay mirrors production, where the tool round-trip completes long
        // before the next token chunk arrives (merge subscribes tokens first).
        when(streamSpec.content()).thenReturn(Flux.defer(() -> {
            String toolResult = capturedTools.get().get(0).call("{\"query\":\"from:bob\"}");
            assertThat(toolResult).contains("threads");
            return Flux.just("You have no matching threads.")
                    .delaySubscription(java.time.Duration.ofMillis(50));
        }));

        StepVerifier.create(chatService.streamChat("conv-gmail", "Any mail from Bob?"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "RUNNING");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "READY");
                    assertThat(event.metadata().get("tools"))
                            .isEqualTo(List.of("gmail_search_threads"));
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOOL_CALL);
                    assertThat(event.metadata()).containsEntry("toolName", "gmail_search_threads");
                    assertThat(event.metadata()).containsEntry("status", "RUNNING");
                    assertThat(event.content()).contains("from:bob");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOOL_RESULT);
                    assertThat(event.metadata()).containsEntry("toolName", "gmail_search_threads");
                    assertThat(event.metadata()).containsEntry("status", "SUCCESS");
                    assertThat(event.content()).contains("threads");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOKEN);
                    assertThat(event.content()).isEqualTo("You have no matching threads.");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS))
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.DONE))
                .verifyComplete();

        assertThat(capturedTools.get()).hasSize(1);
    }

    @Test
    void streamChatWithGmailNotConnectedDegradesToPlainChat() {
        when(gmailProperties.isEnabled()).thenReturn(true);
        when(gmailTokenService.isConnected()).thenReturn(false);

        SyncMcpToolCallbackProvider provider = mock(SyncMcpToolCallbackProvider.class);
        when(mcpToolCallbackProvider.getIfAvailable()).thenReturn(provider);
        when(streamSpec.content()).thenReturn(Flux.just("Plain answer."));

        StepVerifier.create(chatService.streamChat("conv-plain", "Hi"))
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "UNAVAILABLE");
                    assertThat(event.content()).contains("/api/oauth/gmail/authorize");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOKEN);
                    assertThat(event.content()).isEqualTo("Plain answer.");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS))
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.DONE))
                .verifyComplete();

        assertThat(capturedTools.get()).isEmpty();
    }

    @Test
    void streamChatTranslatesMcp401ParseErrorIntoActionableStepStatus() {
        when(gmailProperties.isEnabled()).thenReturn(true);
        when(gmailTokenService.isConnected()).thenReturn(true);

        SyncMcpToolCallbackProvider provider = mock(SyncMcpToolCallbackProvider.class);
        when(provider.getToolCallbacks()).thenThrow(new RuntimeException(
                "Can't parse the jsonResponse JSONRPCResponse[jsonrpc=2.0, result={tools=[{name=create_draft, ...}]}]"));
        when(mcpToolCallbackProvider.getIfAvailable()).thenReturn(provider);
        when(streamSpec.content()).thenReturn(Flux.just("Plain answer."));

        StepVerifier.create(chatService.streamChat("conv-401", "Hi"))
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS);
                    assertThat(event.metadata()).containsEntry("status", "UNAVAILABLE");
                    assertThat(event.content())
                            .contains("returned an HTTP error while listing tools")
                            .contains("reconnect Gmail")
                            .doesNotContain("JSONRPCResponse");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOKEN);
                    assertThat(event.content()).isEqualTo("Plain answer.");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.STEP_STATUS))
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.DONE))
                .verifyComplete();
    }

    @Test
    void getHistoryMapsStoredMessagesToDtos() {
        when(sessionService.getMessages("conv-2")).thenReturn(List.of(
                UserMessage.builder().text("What is Spring AI?").build(),
                AssistantMessage.builder().content("It is an AI framework for Spring.").build()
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

    private static ToolCallback toolCallbackNamed(String name, String result) {
        ToolDefinition definition = DefaultToolDefinition.builder()
                .name(name)
                .description("test tool")
                .inputSchema("{\"type\":\"object\"}")
                .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return result;
            }
        };
    }
}
