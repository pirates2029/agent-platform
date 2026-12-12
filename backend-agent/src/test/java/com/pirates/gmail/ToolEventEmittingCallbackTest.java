package com.pirates.gmail;

import com.pirates.api.dto.AgentEvent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolEventEmittingCallbackTest {

    private static ToolCallback delegate(String name, String result) {
        ToolDefinition definition = DefaultToolDefinition.builder()
                .name(name).description("d").inputSchema("{}").build();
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

    @Test
    void emitsToolCallThenToolResultAroundDelegate() {
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        ToolEventEmittingCallback callback =
                new ToolEventEmittingCallback(delegate("gmail_search_threads", "{\"threads\":[]}"), "conv-1", sink);

        StepVerifier.create(sink.asFlux())
                .then(() -> assertThat(callback.call("{\"query\":\"x\"}")).contains("threads"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOOL_CALL);
                    assertThat(event.metadata()).containsEntry("toolName", "gmail_search_threads");
                    assertThat(event.metadata()).containsEntry("status", "RUNNING");
                    assertThat(event.content()).contains("x");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOOL_RESULT);
                    assertThat(event.metadata()).containsEntry("status", "SUCCESS");
                    assertThat(event.content()).contains("threads");
                })
                .thenCancel()
                .verify();
    }

    @Test
    void exposesSanitizedToolDefinitionWithoutDefs() {
        ToolDefinition definitionWithDefs = DefaultToolDefinition.builder()
                .name("gmail_create_draft")
                .description("Create draft")
                .inputSchema("{\"type\":\"object\",\"properties\":{\"attachments\":{\"items\":{\"$ref\":\"#/$defs/Attachment\"}}},"
                        + "\"$defs\":{\"Attachment\":{\"type\":\"object\",\"properties\":{\"content\":{\"type\":\"string\"}}}}}")
                .build();
        ToolCallback delegate = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definitionWithDefs;
            }

            @Override
            public String call(String toolInput) {
                return toolInput; // invocation arguments pass through untouched
            }
        };
        ToolEventEmittingCallback callback = new ToolEventEmittingCallback(
                delegate, "conv-3", Sinks.many().unicast().onBackpressureBuffer());

        assertThat(callback.getToolDefinition().name()).isEqualTo("gmail_create_draft");
        assertThat(callback.getToolDefinition().inputSchema())
                .doesNotContain("$defs")
                .doesNotContain("$ref")
                .contains("content");
        assertThat(callback.call("{\"subject\":\"hi\"}")).isEqualTo("{\"subject\":\"hi\"}");
    }

    @Test
    void emitsFailedToolResultAndRethrowsDelegateErrors() {
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        ToolCallback failing = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder().name("gmail_send_message").description("d").inputSchema("{}").build();
            }

            @Override
            public String call(String toolInput) {
                throw new IllegalStateException("server exploded");
            }
        };
        ToolEventEmittingCallback callback = new ToolEventEmittingCallback(failing, "conv-2", sink);

        StepVerifier.create(sink.asFlux())
                .then(() -> assertThatThrownBy(() -> callback.call("{}"))
                        .isInstanceOf(IllegalStateException.class))
                .assertNext(event -> assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOOL_CALL))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo(AgentEvent.EventType.TOOL_RESULT);
                    assertThat(event.metadata()).containsEntry("status", "FAILED");
                    assertThat(event.content()).contains("server exploded");
                })
                .thenCancel()
                .verify();
    }
}
