package com.example.docs;

import io.modelcontextprotocol.spec.McpSchema;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Small command line for trying the server through the MCP client. */
public final class ClientCli {

    private static final String HELP = """
            Commands:
              tools           list the server's tools
              prompts         list the server's prompts
              docs            list the documents
              read <doc_id>   read a document (tool)
              open <doc_id>   read a document (resource)
              edit <doc_id>   replace text in a document
              prompt <name> <doc_id...>  show a prompt
              help            show this list
              quit            exit""";

    public static void main(String[] args) throws IOException {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");

        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try (var client = DocumentClient.connect()) {
            System.out.println("Connected to the server.\n" + HELP);
            String line;
            while ((line = prompt(input, "> ")) != null) {
                String[] words = line.trim().split("\\s+", 2);
                String command = words[0];
                String docId = words.length > 1 ? words[1] : "";
                if (command.equals("quit")) {
                    break;
                }
                try {
                    run(client, input, command, docId);
                } catch (RuntimeException e) {
                    System.out.println("Error: " + e.getMessage());
                }
            }
        }
    }

    private static void run(DocumentClient client, BufferedReader input, String command, String docId)
            throws IOException {
        if (List.of("read", "open", "edit").contains(command) && docId.isEmpty()) {
            System.out.println("Usage: " + command + " <doc_id>");
            return;
        }
        switch (command) {
            case "" -> { }
            case "tools" -> client.listTools()
                    .forEach(tool -> System.out.println(tool.name() + " - " + tool.description()));
            case "prompts" -> client.listPrompts()
                    .forEach(p -> System.out.println(p.name() + " "
                            + p.arguments().stream().map(a -> "<" + a.name() + ">").collect(Collectors.joining(" "))
                            + " - " + p.description()));
            case "docs" -> printContents(client.readResource("docs://documents"));
            case "read" -> printResult(client.callTool("read_doc_contents", Map.of("doc_id", docId)));
            case "open" -> printContents(client.readResource("docs://documents/" + docId));
            case "edit" -> {
                String oldText = prompt(input, "Text to replace: ");
                String newText = prompt(input, "New text: ");
                if (oldText != null && newText != null) {
                    printResult(client.callTool("edit_document",
                            Map.of("doc_id", docId, "old_str", oldText, "new_str", newText)));
                }
            }
            case "prompt" -> {
                String[] parts = docId.split("\\s+");
                var found = client.listPrompts().stream().filter(p -> p.name().equals(parts[0])).findFirst();
                if (found.isEmpty() || parts.length - 1 != found.get().arguments().size()) {
                    System.out.println("Usage: prompt <name> <doc_id...>  (type prompts to list them)");
                    return;
                }
                var arguments = new LinkedHashMap<String, Object>();
                for (int i = 1; i < parts.length; i++) {
                    arguments.put(found.get().arguments().get(i - 1).name(), parts[i]);
                }
                client.getPrompt(parts[0], arguments)
                        .forEach(message -> System.out.println(DocumentClient.asText(message.content())));
            }
            case "help" -> System.out.println(HELP);
            default -> System.out.println("Unknown command. Type help.");
        }
    }

    private static String prompt(BufferedReader input, String label) throws IOException {
        System.out.print(label);
        System.out.flush();
        return input.readLine();
    }

    private static void printResult(McpSchema.CallToolResult result) {
        if (Boolean.TRUE.equals(result.isError())) {
            System.out.print("Error: ");
        }
        result.content().forEach(ClientCli::printContent);
    }

    private static void printContent(McpSchema.Content content) {
        System.out.println(content instanceof McpSchema.TextContent text ? text.text() : content.toString());
    }

    private static void printContents(List<McpSchema.ResourceContents> contents) {
        contents.forEach(item -> System.out.println(
                item instanceof McpSchema.TextResourceContents text ? text.text() : item.toString()));
    }
}
