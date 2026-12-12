package com.pirates.gmail;

import com.pirates.api.dto.AgentEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Sinks;

/**
 * Decorates a {@link ToolCallback} (typically a Gmail MCP tool) so every invocation is
 * reported to the chat SSE stream as {@code TOOL_CALL} → {@code TOOL_RESULT} events.
 *
 * <p>Wrapping is used instead of inspecting streamed {@code ChatResponse} chunks because
 * tool calls happen inside Spring AI's synchronous tool-calling loop on the
 * {@code boundedElastic} thread: the wrapper observes them deterministically, in order,
 * regardless of how the underlying model (Gemini) chunks its stream.
 */
public class ToolEventEmittingCallback implements ToolCallback {

    private static final Logger log = LoggerFactory.getLogger(ToolEventEmittingCallback.class);

    private final ToolCallback delegate;
    private final ToolDefinition sanitizedDefinition;
    private final String conversationId;
    private final Sinks.Many<AgentEvent> sink;

    public ToolEventEmittingCallback(ToolCallback delegate, String conversationId,
                                     Sinks.Many<AgentEvent> sink) {
        this.delegate = delegate;
        this.conversationId = conversationId;
        this.sink = sink;
        // Expose a Gemini-compatible definition (Gmail schemas use $defs/$ref, which
        // Google's JsonSchemaConverter rejects). Invocation still delegates with the
        // model's original arguments, so sanitization only affects the schema the
        // model sees, never the actual tool call.
        ToolDefinition delegateDefinition = delegate.getToolDefinition();
        String inputSchema = delegateDefinition.inputSchema();
        this.sanitizedDefinition = inputSchema == null
                ? delegateDefinition
                : DefaultToolDefinition.builder()
                        .name(delegateDefinition.name())
                        .description(delegateDefinition.description())
                        .inputSchema(ToolSchemaSanitizer.sanitize(inputSchema))
                        .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return sanitizedDefinition;
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return invoke(toolInput, null, false);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return invoke(toolInput, toolContext, true);
    }

    private String invoke(String toolInput, ToolContext toolContext, boolean hasContext) {
        String toolName = delegate.getToolDefinition().name();
        long startedNanos = System.nanoTime();
        // Arguments/results may contain email content: log lengths and timing only, never values.
        log.debug("Tool invocation started conversationId={} tool={} inputLength={}",
                conversationId, toolName, toolInput == null ? 0 : toolInput.length());
        emit(AgentEvent.toolCall(conversationId, toolName, toolInput));
        try {
            String result = hasContext ? delegate.call(toolInput, toolContext) : delegate.call(toolInput);
            log.debug("Tool invocation succeeded conversationId={} tool={} resultLength={} durationMs={}",
                    conversationId, toolName, result == null ? 0 : result.length(), elapsedMillis(startedNanos));
            emit(AgentEvent.toolResult(conversationId, toolName, result, true));
            return result;
        } catch (RuntimeException ex) {
            log.warn("Tool invocation failed conversationId={} tool={} durationMs={} error={}",
                    conversationId, toolName, elapsedMillis(startedNanos), summarizeError(ex.getMessage()));
            emit(AgentEvent.toolResult(conversationId, toolName, ex.getMessage(), false));
            throw ex;
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static String summarizeError(String message) {
        if (message == null || message.isBlank()) {
            return "unknown error";
        }
        String firstLine = message.lines().findFirst().orElse(message).strip();
        return firstLine.length() <= 200 ? firstLine : firstLine.substring(0, 200) + "…";
    }

    private void emit(AgentEvent event) {
        Sinks.EmitResult result = sink.tryEmitNext(event);
        if (result.isFailure()) {
            // Best-effort UI notification only: never fail the tool call because of the sink.
            log.debug("Could not emit {} event for conversation {}: {}", event.type(), conversationId, result);
        }
    }
}
