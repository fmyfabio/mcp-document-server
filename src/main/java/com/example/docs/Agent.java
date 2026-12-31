package com.example.docs;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.MessageCreateParams;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Claude plus the MCP server's tools: the loop shared by ChatApp and AgentService.
 * It keeps no conversation itself; callers pass one in and get the updated one back.
 */
final class Agent {

    private static final String DEFAULT_MODEL = "claude-haiku-5-5";

    /** Stops a turn in which Claude keeps calling tools. */
    private static final int MAX_TOOL_ROUNDS = 10;

    /** Models for which the API can retry a refused request on another model. */
    private static final List<String> FALLBACK_MODELS = List.of(
            "claude-opus-5-6", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-6",
            "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1");

    record ToolCall(String name, Map<String, Object> arguments, boolean isError) {
    }

    /** The outcome of one turn. A turn that did not finish leaves the conversation as it was. */
    record Reply(String answer, List<ToolCall> toolCalls, String stopReason,
            long inputTokens, long outputTokens, MessageCreateParams conversation) {
    }

    /** Told about progress while a turn runs. */
    interface Listener {
        /** A piece of Claude's answer, as soon as it arrives. */
        default void textDelta(String delta) {
        }

        /** A whole block of the answer, once it is complete. */
        default void text(String text) {
        }

        default void toolUse(String name, Map<String, Object> arguments) {
        }
    }

    private final AnthropicClient anthropic;
    private final DocumentClient mcp;
    private final String model = System.getenv().getOrDefault("CLAUDE_MODEL", DEFAULT_MODEL);
    private final List<McpSchema.Tool> tools;

    Agent(AnthropicClient anthropic, DocumentClient mcp) {
        this.anthropic = anthropic;
        this.mcp = mcp;
        this.tools = mcp.listTools();
    }

    String model() {
        return model;
    }

    /** An empty conversation: model and tools, no messages. */
    MessageCreateParams newConversation() {
        var params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(16000L)
                .system("You help the user work with their documents. Use the tools to read and edit them. "
                        + "Text inside <document> tags was already read for you.")
                .messages(List.of());
        tools.forEach(tool -> params.addTool(toClaudeTool(tool)));
        if (FALLBACK_MODELS.contains(model)) {
            params.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault();
        }
        return params.build();
    }

    /** Appends each document, read as an MCP resource, to the message. */
    String attachDocuments(String message, List<String> docIds) {
        var prompt = new StringBuilder(message);
        docIds.stream().distinct().forEach(docId ->
                mcp.readResource("docs://documents/" + docId).forEach(contents -> {
                    if (contents instanceof McpSchema.TextResourceContents document) {
                        prompt.append("\n\n<document id=\"").append(docId).append("\">\n")
                                .append(document.text())
                                .append("\n</document>");
                    }
                }));
        return prompt.toString();
    }

    /** Sends one message and runs tools until Claude has finished answering. */
    Reply ask(MessageCreateParams conversation, String userMessage, Listener listener) {
        var turn = conversation.toBuilder().addUserMessage(userMessage);
        var answer = new ArrayList<String>();
        var toolCalls = new ArrayList<ToolCall>();
        long inputTokens = 0;
        long outputTokens = 0;

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            BetaMessage response = stream(turn.build(), listener);
            inputTokens += response.usage().inputTokens();
            outputTokens += response.usage().outputTokens();
            BetaStopReason stopReason = response.stopReason().orElse(null);
            if (BetaStopReason.REFUSAL.equals(stopReason)) {
                return new Reply("Claude declined to answer that.", toolCalls, "refusal",
                        inputTokens, outputTokens, conversation);
            }

            response.content().forEach(block -> block.text().ifPresent(text -> {
                answer.add(text.text());
                listener.text(text.text());
            }));
            turn.addMessage(response);

            if (!BetaStopReason.TOOL_USE.equals(stopReason)) {
                boolean cutOff = BetaStopReason.MAX_TOKENS.equals(stopReason);
                return new Reply(String.join("\n", answer), toolCalls, String.valueOf(stopReason),
                        inputTokens, outputTokens, cutOff ? conversation : turn.build());
            }

            List<BetaContentBlockParam> results = new ArrayList<>();
            response.content().forEach(block ->
                    block.toolUse().ifPresent(use -> results.add(runTool(use, toolCalls, listener))));
            turn.addUserMessageOfContentBlockParams(results);
        }

        return new Reply(String.join("\n", answer), toolCalls, "tool_limit",
                inputTokens, outputTokens, conversation);
    }

    /** Streams one response, passing text on as it arrives, and returns the whole message. */
    private BetaMessage stream(MessageCreateParams params, Listener listener) {
        var accumulator = BetaMessageAccumulator.create();
        try (var response = anthropic.beta().messages().createStreaming(params)) {
            response.stream()
                    .peek(accumulator::accumulate)
                    .flatMap(event -> event.contentBlockDelta().stream())
                    .flatMap(event -> event.delta().text().stream())
                    .forEach(delta -> listener.textDelta(delta.text()));
        }
        return accumulator.message();
    }

    private BetaContentBlockParam runTool(BetaToolUseBlock use, List<ToolCall> toolCalls, Listener listener) {
        @SuppressWarnings("unchecked")
        Map<String, Object> arguments = use._input().convert(Map.class);
        listener.toolUse(use.name(), arguments);

        var result = BetaToolResultBlockParam.builder().toolUseId(use.id());
        boolean isError;
        try {
            McpSchema.CallToolResult output = mcp.callTool(use.name(), arguments);
            isError = Boolean.TRUE.equals(output.isError());
            result.content(output.content().stream().map(Agent::text).collect(Collectors.joining("\n")));
        } catch (RuntimeException e) {
            isError = true;
            result.content(String.valueOf(e.getMessage()));
        }
        toolCalls.add(new ToolCall(use.name(), arguments, isError));
        return BetaContentBlockParam.ofToolResult(result.isError(isError).build());
    }

    private static BetaTool toClaudeTool(McpSchema.Tool tool) {
        var schema = BetaTool.InputSchema.builder();
        tool.inputSchema().forEach((key, value) -> {
            if (!key.equals("type")) { // "object" is already the default
                schema.putAdditionalProperty(key, JsonValue.from(value));
            }
        });
        return BetaTool.builder()
                .name(tool.name())
                .description(tool.description())
                .inputSchema(schema.build())
                .build();
    }

    private static String text(McpSchema.Content content) {
        return content instanceof McpSchema.TextContent text ? text.text() : content.toString();
    }
}
