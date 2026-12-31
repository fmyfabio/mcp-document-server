package com.example.docs;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** MCP client, over stdio (starting the server as a child process) or over HTTP. */
final class DocumentClient implements AutoCloseable {

    private final McpSyncClient client;

    private DocumentClient(McpClientTransport transport) {
        client = McpClient.sync(transport)
                .clientInfo(McpSchema.Implementation.builder("DocumentClient", "1.0.0").build())
                .build();
        try {
            client.initialize();
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
    }

    /** Connects to the server at MCP_SERVER_URL if it is set, or else starts one. */
    static DocumentClient connect() {
        String url = System.getenv("MCP_SERVER_URL");
        if (url == null || url.isBlank()) {
            return startServer();
        }
        var uri = URI.create(url);
        return new DocumentClient(HttpClientStreamableHttpTransport
                .builder(uri.getScheme() + "://" + uri.getRawAuthority())
                .endpoint(uri.getRawPath())
                .build());
    }

    /** Starts DocumentServer with the same Java and classpath as this program, and connects to it. */
    private static DocumentClient startServer() {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var parameters = ServerParameters.builder(java).args(List.of(
                "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn",
                "-cp", System.getProperty("java.class.path"),
                DocumentServer.class.getName())).build();
        var transport = new StdioClientTransport(parameters, McpJsonDefaults.getMapper());
        transport.setStdErrorHandler(System.err::println);
        return new DocumentClient(transport);
    }

    List<McpSchema.Tool> listTools() {
        return client.listTools().tools();
    }

    McpSchema.CallToolResult callTool(String name, Map<String, Object> arguments) {
        return client.callTool(McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
    }

    List<McpSchema.Prompt> listPrompts() {
        return client.listPrompts().prompts();
    }

    List<McpSchema.PromptMessage> getPrompt(String name, Map<String, Object> arguments) {
        return client.getPrompt(McpSchema.GetPromptRequest.builder(name).arguments(arguments).build()).messages();
    }

    /** Asks the server which values fit a prompt argument, given what has been typed so far. */
    List<String> completePromptArgument(String prompt, String argument, String typed) {
        var request = McpSchema.CompleteRequest
                .builder(new McpSchema.PromptReference(prompt),
                        new McpSchema.CompleteRequest.CompleteArgument(argument, typed))
                .build();
        return client.completeCompletion(request).completion().values();
    }

    /** Prompt content as plain text, with embedded documents wrapped in document tags. */
    static String asText(McpSchema.Content content) {
        if (content instanceof McpSchema.TextContent text) {
            return text.text();
        }
        if (content instanceof McpSchema.EmbeddedResource embedded
                && embedded.resource() instanceof McpSchema.TextResourceContents document) {
            String docId = document.uri().substring(document.uri().lastIndexOf('/') + 1);
            return "<document id=\"" + docId + "\">\n" + document.text() + "\n</document>";
        }
        return content.toString();
    }

    List<McpSchema.ResourceContents> readResource(String uri) {
        return client.readResource(McpSchema.ReadResourceRequest.builder(uri).build()).contents();
    }

    /** Reads the list of documents from the server's resource. */
    List<String> documentIds() {
        var contents = (McpSchema.TextResourceContents) readResource("docs://documents").get(0);
        try {
            return List.of(McpJsonDefaults.getMapper().readValue(contents.text(), String[].class));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        client.closeGracefully();
    }
}
