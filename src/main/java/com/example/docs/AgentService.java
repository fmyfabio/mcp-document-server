package com.example.docs;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.beta.messages.MessageCreateParams;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The agent as a REST API, for other services to call. Listens on this machine only. */
public final class AgentService extends HttpServlet {

    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final int MAX_CONVERSATIONS = 100;
    private static final int MAX_PARALLEL_TURNS = 4;
    private static final Pattern CONVERSATION = Pattern.compile("/v1/conversations/([\\w-]+)(/messages)?");

    /** One caller's conversation. The lock keeps two turns from running on it at once. */
    private static final class Conversation {
        final ReentrantLock lock = new ReentrantLock();
        final List<Map<String, String>> history = new ArrayList<>();
        MessageCreateParams params;

        Conversation(MessageCreateParams params) {
            this.params = params;
        }
    }

    /** An error to report to the caller. */
    private static final class ApiError extends RuntimeException {
        final int status;

        ApiError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final transient Agent agent;
    private final transient DocumentClient mcp;
    private final byte[] authorization;
    private final transient Map<String, Conversation> conversations = new ConcurrentHashMap<>();
    private final transient Semaphore turns = new Semaphore(MAX_PARALLEL_TURNS);

    private AgentService(Agent agent, DocumentClient mcp, String token) {
        this.agent = agent;
        this.mcp = mcp;
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8081;

        // Callers must present this token. It is this service's own, not an Anthropic key.
        String token = System.getenv("AGENT_API_TOKEN");
        boolean generated = token == null || token.isBlank();
        if (generated) {
            byte[] bytes = new byte[24];
            new SecureRandom().nextBytes(bytes);
            token = HexFormat.of().formatHex(bytes);
        }

        try (var anthropic = new AutoCloseableClient();
                var mcp = DocumentClient.connect()) {
            var agent = new Agent(anthropic.client, mcp);
            var http = new Server();
            var connector = new ServerConnector(http);
            connector.setHost("127.0.0.1");
            connector.setPort(port);
            http.addConnector(connector);

            var context = new ServletContextHandler();
            context.addServlet(new ServletHolder(new AgentService(agent, mcp, token)), "/*");
            http.setHandler(context);
            http.start();

            System.out.println("Agent service listening on http://127.0.0.1:" + port
                    + " (model: " + agent.model() + ", Ctrl-C to stop)");
            if (generated) {
                System.out.println("AGENT_API_TOKEN was not set. Token for this run: " + token);
            }
            http.join();
        }
    }

    private static final class AutoCloseableClient implements AutoCloseable {
        final com.anthropic.client.AnthropicClient client = AnthropicOkHttpClient.fromEnv();

        @Override
        public void close() {
            client.close();
        }
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            String header = String.valueOf(request.getHeader("Authorization"));
            if (!MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
                throw new ApiError(401, "Missing or wrong bearer token");
            }
            route(request, response);
        } catch (ApiError e) {
            send(response, e.status, Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            // Details go to the service's log, not to the caller.
            e.printStackTrace();
            var error = Map.of("error", "Claude or the MCP server failed. See the service log.");
            if (response.isCommitted()) {
                new EventStream(response).send("error", error); // a stream already started
            } else {
                send(response, 502, error);
            }
        }
    }

    private void route(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String method = request.getMethod();
        String path = request.getRequestURI();

        if (path.equals("/v1/documents") && method.equals("GET")) {
            send(response, 200, Map.of("documents", mcp.documentIds()));
        } else if (path.equals("/v1/prompts") && method.equals("GET")) {
            send(response, 200, Map.of("prompts", prompts()));
        } else if (path.equals("/v1/ask") && method.equals("POST")) {
            // A single question: the conversation is thrown away afterwards.
            runTurn(new Conversation(agent.newConversation()), request, response);
        } else if (path.equals("/v1/conversations") && method.equals("POST")) {
            if (conversations.size() >= MAX_CONVERSATIONS) {
                throw new ApiError(429, "Too many open conversations. Delete one first.");
            }
            String id = UUID.randomUUID().toString();
            conversations.put(id, new Conversation(agent.newConversation()));
            send(response, 201, Map.of("id", id));
        } else {
            var match = CONVERSATION.matcher(path);
            if (!match.matches()) {
                throw new ApiError(404, "No such endpoint");
            }
            var conversation = conversations.get(match.group(1));
            if (conversation == null) {
                throw new ApiError(404, "No such conversation");
            }
            boolean messages = match.group(2) != null;
            if (messages && method.equals("POST")) {
                runTurn(conversation, request, response);
            } else if (!messages && method.equals("GET")) {
                List<Map<String, String>> history;
                synchronized (conversation.history) {
                    history = List.copyOf(conversation.history);
                }
                send(response, 200, Map.of("id", match.group(1), "messages", history));
            } else if (!messages && method.equals("DELETE")) {
                conversations.remove(match.group(1));
                response.setStatus(204);
            } else {
                throw new ApiError(405, "Method not allowed");
            }
        }
    }

    /** Answers with JSON, or with Server-Sent Events if the caller accepts text/event-stream. */
    private void runTurn(Conversation conversation, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        Map<?, ?> body = body(request);
        boolean streaming = String.valueOf(request.getHeader("Accept")).contains("text/event-stream");
        if (!turns.tryAcquire()) {
            throw new ApiError(429, "Too many requests at once. Try again shortly.");
        }
        try {
            if (!conversation.lock.tryLock()) {
                throw new ApiError(409, "This conversation is still answering the previous message");
            }
            try {
                String message = message(body);
                var events = streaming ? new EventStream(response) : null;
                var reply = agent.ask(conversation.params, message, events == null ? new Agent.Listener() {
                } : events);
                conversation.params = reply.conversation();
                synchronized (conversation.history) {
                    conversation.history.add(Map.of("role", "user", "text", message));
                    conversation.history.add(Map.of("role", "assistant", "text", reply.answer()));
                }

                var result = new LinkedHashMap<String, Object>();
                result.put("answer", reply.answer());
                result.put("toolCalls", reply.toolCalls());
                result.put("stopReason", reply.stopReason());
                result.put("usage", Map.of(
                        "inputTokens", reply.inputTokens(),
                        "outputTokens", reply.outputTokens()));
                if (events == null) {
                    send(response, 200, result);
                } else {
                    if (reply.stopReason().equals("refusal")) {
                        events.textDelta(reply.answer());
                    }
                    result.remove("answer"); // already sent piece by piece
                    events.send("done", result);
                }
            } finally {
                conversation.lock.unlock();
            }
        } finally {
            turns.release();
        }
    }

    /**
     * Writes a turn's progress as Server-Sent Events. If the caller goes away the turn still finishes,
     * so that the conversation stays in step with any edits already made.
     */
    private static final class EventStream implements Agent.Listener {
        private final HttpServletResponse response;
        private boolean closed;

        EventStream(HttpServletResponse response) {
            this.response = response;
        }

        @Override
        public void textDelta(String delta) {
            send("text", Map.of("text", delta));
        }

        @Override
        public void toolUse(String name, Map<String, Object> arguments) {
            send("tool_use", Map.of("name", name, "arguments", arguments));
        }

        void send(String event, Object data) {
            if (closed) {
                return;
            }
            try {
                if (!response.isCommitted()) {
                    response.setContentType("text/event-stream");
                    response.setCharacterEncoding("UTF-8");
                    response.setHeader("Cache-Control", "no-cache");
                }
                // The JSON is on one line, as an SSE data field must be.
                String json = McpJsonDefaults.getMapper().writeValueAsString(data);
                response.getOutputStream().write(
                        ("event: " + event + "\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
                response.flushBuffer();
            } catch (IOException e) {
                closed = true;
            }
        }
    }

    /** The message for Claude, from either "text" (with optional "documents") or "prompt". */
    private String message(Map<?, ?> body) {
        if (body.get("prompt") instanceof Map<?, ?> prompt && body.get("text") == null) {
            return promptText(prompt);
        }
        if (!(body.get("text") instanceof String text) || text.isBlank() || body.get("prompt") != null) {
            throw new ApiError(400, "Send either \"text\" or \"prompt\"");
        }
        Object documents = body.get("documents") == null ? List.of() : body.get("documents");
        if (!(documents instanceof List<?> list)) {
            throw new ApiError(400, "\"documents\" must be a list of document ids");
        }
        return agent.attachDocuments(text, list.stream().map(this::requireDocument).toList());
    }

    private String promptText(Map<?, ?> prompt) {
        var found = mcp.listPrompts().stream()
                .filter(p -> p.name().equals(prompt.get("name")))
                .findFirst()
                .orElseThrow(() -> new ApiError(400, "Unknown prompt"));
        var given = prompt.get("arguments") instanceof Map<?, ?> map ? map : Map.of();
        var arguments = new LinkedHashMap<String, Object>();
        for (var argument : found.arguments()) {
            // Every argument of this server's prompts is a document id.
            arguments.put(argument.name(), requireDocument(given.get(argument.name())));
        }
        return mcp.getPrompt(found.name(), arguments).stream()
                .map(m -> DocumentClient.asText(m.content()))
                .collect(Collectors.joining("\n\n"));
    }

    private String requireDocument(Object docId) {
        if (docId instanceof String id && mcp.documentIds().contains(id)) {
            return id;
        }
        throw new ApiError(400, "Missing or unknown document id: " + docId);
    }

    private List<Map<String, Object>> prompts() {
        return mcp.listPrompts().stream()
                .map(p -> Map.<String, Object>of(
                        "name", p.name(),
                        "description", p.description(),
                        "arguments", p.arguments().stream().map(McpSchema.PromptArgument::name).toList()))
                .toList();
    }

    private static Map<?, ?> body(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new ApiError(413, "Request body is too large");
        }
        try {
            Map<?, ?> body = McpJsonDefaults.getMapper()
                    .readValue(new String(bytes, StandardCharsets.UTF_8), Map.class);
            if (body != null) {
                return body;
            }
        } catch (IOException | RuntimeException e) {
            // reported below
        }
        throw new ApiError(400, "The body must be a JSON object");
    }

    private static void send(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getOutputStream().write(McpJsonDefaults.getMapper().writeValueAsBytes(body));
    }
}
