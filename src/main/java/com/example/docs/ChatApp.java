package com.example.docs;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.beta.messages.MessageCreateParams;

import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Chat with Claude, which can use the MCP server's tools. The Java version of the course's main.py. */
public final class ChatApp {

    private static final Pattern MENTION = Pattern.compile("@([\\w.-]*\\w)");

    private final Agent agent;
    private final DocumentClient mcp;
    private final List<McpSchema.Prompt> prompts;

    /** Model, tools and every completed turn so far. */
    private MessageCreateParams conversation;

    private ChatApp(Agent agent, DocumentClient mcp) {
        this.agent = agent;
        this.mcp = mcp;
        this.prompts = mcp.listPrompts();
        this.conversation = agent.newConversation();
    }

    public static void main(String[] args) throws IOException {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        // fromEnv() takes ANTHROPIC_API_KEY or an `ant auth login` profile.
        AnthropicClient anthropic = AnthropicOkHttpClient.fromEnv();
        try (var mcp = DocumentClient.connect();
                var input = new ChatInput(mcp, mcp.documentIds(), mcp.listPrompts())) {
            var agent = new Agent(anthropic, mcp);
            var chat = new ChatApp(agent, mcp);
            System.out.println("""
                    Chat with your documents (model: %s).
                    Type / for prompts and @ for documents. Press Tab to complete. Type quit to exit."""
                    .formatted(agent.model()));
            while (true) {
                String line = input.readLine();
                if (line == null || line.trim().equals("quit")) {
                    break;
                }
                if (line.isBlank()) {
                    continue;
                }
                try {
                    String message = chat.toPrompt(line.trim());
                    if (message != null) {
                        chat.ask(message);
                    }
                } catch (RuntimeException e) {
                    System.out.println("Error: " + e.getMessage());
                }
            }
        } finally {
            anthropic.close();
        }
    }

    /** Turns what the user typed into the message for Claude, or null if there is nothing to send. */
    private String toPrompt(String line) {
        if (line.startsWith("/")) {
            return runPrompt(line.substring(1).split("\\s+"));
        }

        // Attach each mentioned document.
        return agent.attachDocuments(line, MENTION.matcher(line).results().map(match -> match.group(1)).toList());
    }

    /** Fetches a server prompt, filling its arguments with what follows the command. */
    private String runPrompt(String[] words) {
        var found = prompts.stream().filter(p -> p.name().equals(words[0])).findFirst();
        if (found.isEmpty()) {
            System.out.println("Unknown command. Type / to list the prompts.");
            return null;
        }
        var expected = found.get().arguments();
        if (words.length - 1 != expected.size()) {
            System.out.println("Usage: /" + words[0] + expected.stream()
                    .map(argument -> " <" + argument.name() + ">")
                    .collect(Collectors.joining()));
            return null;
        }

        var arguments = new LinkedHashMap<String, Object>();
        for (int i = 0; i < expected.size(); i++) {
            String value = words[i + 1];
            arguments.put(expected.get(i).name(), value.startsWith("@") ? value.substring(1) : value);
        }
        var messages = mcp.getPrompt(words[0], arguments);
        System.out.println("[prompt] " + words[0] + " " + arguments);
        return messages.stream()
                .map(message -> DocumentClient.asText(message.content()))
                .collect(Collectors.joining("\n\n"));
    }

    private void ask(String userMessage) {
        var reply = agent.ask(conversation, userMessage, new Agent.Listener() {
            @Override
            public void text(String text) {
                System.out.println(text);
            }

            @Override
            public void toolUse(String name, Map<String, Object> arguments) {
                System.out.println("[tool] " + name + " " + arguments);
            }
        });
        conversation = reply.conversation();
        switch (reply.stopReason()) {
            case "refusal" -> System.out.println(reply.answer());
            case "max_tokens" -> System.out.println("(The answer was cut off and will not be remembered.)");
            case "tool_limit" -> System.out.println("(Too many tool calls; this turn will not be remembered.)");
            default -> { }
        }
    }
}
