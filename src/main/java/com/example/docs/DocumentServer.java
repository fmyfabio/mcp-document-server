package com.example.docs;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncCompletionSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceTemplateSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public final class DocumentServer {

    private static final String DOCS_URI = "docs://documents";

    private static final DocumentStore store = new DocumentStore();

    /** Speaks stdio by default, or HTTP with {@code --http [port]}. */
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            configure(McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))).build();
        } else if (args[0].equals("--http")) {
            serveHttp(args.length > 1 ? Integer.parseInt(args[1]) : 8080);
        } else {
            System.err.println("Usage: DocumentServer [--http [port]]");
            System.exit(2);
        }
    }

    /** Serves MCP's Streamable HTTP transport on this machine only: there is no authentication. */
    private static void serveHttp(int port) throws Exception {
        // Checking these headers stops web pages from reaching the server through DNS rebinding.
        var security = DefaultServerTransportSecurityValidator.builder()
                .allowedHosts(List.of("127.0.0.1:" + port, "localhost:" + port))
                .allowedOrigins(List.of("http://127.0.0.1:" + port, "http://localhost:" + port))
                .build();
        var transport = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(McpJsonDefaults.getMapper())
                .mcpEndpoint("/mcp")
                .securityValidator(security)
                .build();
        configure(McpServer.sync(transport)).build();

        var http = new Server();
        var connector = new ServerConnector(http);
        connector.setHost("127.0.0.1");
        connector.setPort(port);
        http.addConnector(connector);

        var context = new ServletContextHandler();
        var servlet = new ServletHolder(transport);
        servlet.setAsyncSupported(true);
        context.addServlet(servlet, "/mcp");
        http.setHandler(context);

        http.start();
        System.out.println("MCP server listening on http://127.0.0.1:" + port + "/mcp (Ctrl-C to stop)");
        http.join();
    }

    private static McpServer.SyncSpecification<?> configure(McpServer.SyncSpecification<?> server) {
        return server.serverInfo("DocumentMCP", "1.0.0")
                .capabilities(McpSchema.ServerCapabilities.builder()
                        .tools(false)
                        .resources(false, false)
                        .prompts(false)
                        .completions()
                        .build())
                .tools(readTool(), editTool())
                .resources(documentList())
                .resourceTemplates(documentContent())
                .prompts(prompts())
                .completions(completions().toArray(SyncCompletionSpecification[]::new));
    }

    // Tools: actions the model decides to call.

    private static SyncToolSpecification readTool() {
        var tool = McpSchema.Tool
                .builder("read_doc_contents", objectSchema(Map.of(
                        "doc_id", "Id of the document to read")))
                .description("Read the contents of a document and return it as a string.")
                .build();

        return SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> {
                    try {
                        return result(store.read((String) request.arguments().get("doc_id")), false);
                    } catch (IllegalArgumentException e) {
                        return result(e.getMessage(), true);
                    }
                })
                .build();
    }

    private static SyncToolSpecification editTool() {
        var tool = McpSchema.Tool
                .builder("edit_document", objectSchema(Map.of(
                        "doc_id", "Id of the document to edit",
                        "old_str", "Text to replace. Must match exactly, including whitespace.",
                        "new_str", "New text to insert in place of the old text")))
                .description("Edit a document by replacing a string in its content with a new string.")
                .build();

        return SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> {
                    var arguments = request.arguments();
                    String docId = (String) arguments.get("doc_id");
                    try {
                        store.edit(docId, (String) arguments.get("old_str"), (String) arguments.get("new_str"));
                        return result("Updated " + docId, false);
                    } catch (IllegalArgumentException e) {
                        return result(e.getMessage(), true);
                    }
                })
                .build();
    }

    // Resources: data the client application reads.

    private static SyncResourceSpecification documentList() {
        var resource = McpSchema.Resource.builder(DOCS_URI, "documents")
                .description("Ids of all documents")
                .mimeType("application/json")
                .build();

        return new SyncResourceSpecification(resource, (exchange, request) -> {
            try {
                String json = McpJsonDefaults.getMapper().writeValueAsString(store.ids());
                return contents(request.uri(), "application/json", json);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static SyncResourceTemplateSpecification documentContent() {
        var template = McpSchema.ResourceTemplate.builder(DOCS_URI + "/{doc_id}", "document")
                .description("Contents of one document")
                .mimeType("text/plain")
                .build();

        return new SyncResourceTemplateSpecification(template, (exchange, request) -> {
            String docId = request.uri().substring(DOCS_URI.length() + 1);
            try {
                return contents(request.uri(), "text/plain", store.read(docId));
            } catch (IllegalArgumentException e) {
                throw McpError.RESOURCE_NOT_FOUND.apply(request.uri());
            }
        });
    }

    // Prompts: templates the user picks. Every argument is the id of a document.

    private static List<SyncPromptSpecification> prompts() {
        return List.of(
                prompt("format", "Rewrites the contents of a document in Markdown format.",
                        List.of("doc_id"),
                        ids -> List.of(userText("""
                                Reformat the document with id "%s" using Markdown syntax.
                                Add headers, bullet points and tables where they help, without changing the meaning.
                                Read it with the read_doc_contents tool, then save the result with the edit_document tool.
                                """.formatted(ids.get(0))))),
                prompt("summarize", "Summarizes a document.",
                        List.of("doc_id"),
                        ids -> List.of(
                                userText("Summarize the following document in a few sentences."),
                                userDocument(ids.get(0)))),
                prompt("compare", "Compares two documents.",
                        List.of("first_doc", "second_doc"),
                        ids -> List.of(
                                userText("Compare the following two documents: what they share and how they differ."),
                                userDocument(ids.get(0)),
                                userDocument(ids.get(1)))));
    }

    private static SyncPromptSpecification prompt(String name, String description, List<String> argumentNames,
            Function<List<String>, List<McpSchema.PromptMessage>> messages) {
        var arguments = argumentNames.stream()
                .map(argument -> McpSchema.PromptArgument.builder(argument)
                        .description("Id of a document")
                        .required(true)
                        .build())
                .toList();
        var prompt = McpSchema.Prompt.builder(name)
                .description(description)
                .arguments(arguments)
                .build();

        return new SyncPromptSpecification(prompt, (exchange, request) -> {
            var docIds = argumentNames.stream()
                    .map(argument -> requireDocument(request.arguments().get(argument)))
                    .toList();
            return McpSchema.GetPromptResult.builder(messages.apply(docIds)).build();
        });
    }

    // Completion: the values the server suggests while the user types a prompt argument.

    private static List<SyncCompletionSpecification> completions() {
        return prompts().stream()
                .map(specification -> new SyncCompletionSpecification(
                        new McpSchema.PromptReference(specification.prompt().name()),
                        (exchange, request) -> {
                            String typed = request.argument().value().toLowerCase();
                            var matches = store.ids().stream()
                                    .filter(id -> id.toLowerCase().startsWith(typed))
                                    .toList();
                            return new McpSchema.CompleteResult(
                                    new McpSchema.CompleteResult.CompleteCompletion(matches, matches.size(), false));
                        }))
                .toList();
    }

    private static String requireDocument(Object docId) {
        if (docId instanceof String id && store.ids().contains(id)) {
            return id;
        }
        throw McpError.builder(McpSchema.ErrorCodes.INVALID_PARAMS)
                .message("Doc with id " + docId + " not found")
                .build();
    }

    private static McpSchema.PromptMessage userText(String text) {
        return McpSchema.PromptMessage
                .builder(McpSchema.Role.USER, McpSchema.TextContent.builder(text).build())
                .build();
    }

    /** A message that carries the document itself, as an embedded resource. */
    private static McpSchema.PromptMessage userDocument(String docId) {
        var contents = McpSchema.TextResourceContents.builder(DOCS_URI + "/" + docId, store.read(docId))
                .mimeType("text/plain")
                .build();
        return McpSchema.PromptMessage
                .builder(McpSchema.Role.USER, McpSchema.EmbeddedResource.builder(contents).build())
                .build();
    }

    // Helpers

    /** JSON Schema for an object whose properties are all required strings. */
    private static Map<String, Object> objectSchema(Map<String, String> descriptions) {
        Map<String, Object> properties = new LinkedHashMap<>();
        descriptions.forEach((name, description) ->
                properties.put(name, Map.of("type", "string", "description", description)));
        return Map.of(
                "type", "object",
                "properties", properties,
                "required", List.copyOf(properties.keySet()));
    }

    private static McpSchema.CallToolResult result(String text, boolean isError) {
        return McpSchema.CallToolResult.builder()
                .addTextContent(text)
                .isError(isError)
                .build();
    }

    private static McpSchema.ReadResourceResult contents(String uri, String mimeType, String text) {
        return McpSchema.ReadResourceResult
                .builder(List.of(McpSchema.TextResourceContents.builder(uri, text)
                        .mimeType(mimeType)
                        .build()))
                .build();
    }
}
