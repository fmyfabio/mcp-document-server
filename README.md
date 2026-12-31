# Document MCP server (Java)

Built with the official [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk). Needs JDK 21 and Maven, installed here in `~/Tools` and added to the PATH in `~/.zshrc`.

## What it exposes

| Kind | Name | Purpose |
|---|---|---|
| Tool | `read_doc_contents` | Read a document |
| Tool | `edit_document` | Replace text in a document |
| Resource | `docs://documents` | List of document ids |
| Resource template | `docs://documents/{doc_id}` | Contents of one document |
| Prompt | `format <doc_id>` | Rewrite a document in Markdown |
| Prompt | `summarize <doc_id>` | Summarize a document |
| Prompt | `compare <first_doc> <second_doc>` | Compare two documents |
| Completion | prompt arguments | Suggests document ids |

Documents are kept in memory, so edits are lost when the server stops.

## Build

```bash
mvn package
```

## Use the client

`DocumentClient` is the MCP client, and `ClientCli` is a small command line on top of it. It starts the server itself over stdio.

```bash
java -cp target/document-mcp-server.jar com.example.docs.ClientCli
```

Type `help` for the commands and `quit` to exit.

## Chat with Claude

`ChatApp` is the Java version of the course's `main.py`: Claude answers your questions and uses the server's tools. API calls are billed, and your questions and the documents used are sent to Anthropic.

Sign in once:

```bash
ant auth login   # or set ANTHROPIC_API_KEY, ant CLI: https://platform.claude.com/docs/en/cli-sdks-libraries/cli/quickstart
```

Then start the chat:

```bash
java -cp target/document-mcp-server.jar com.example.docs.ChatApp
```

Try `What are the contents of the report.pdf document?`, or run `/compare plan.md spec.txt`. Typing `/` lists the server's prompts and `@` lists the documents; keep typing and press Tab to complete a command, argument or mention.

The model is `claude-haiku-5-5`, the cheapest one. To use another, set `CLAUDE_MODEL`, for example `CLAUDE_MODEL=claude-sonnet-5-6`.

## Run it over HTTP

stdio is the default. To run one server that several clients share:

```bash
java -jar target/document-mcp-server.jar --http        # port 8080; or --http 9000
```

Point `ClientCli` or `ChatApp` at it:

```bash
MCP_SERVER_URL=http://127.0.0.1:8080/mcp java -cp target/document-mcp-server.jar com.example.docs.ChatApp
```

Or Claude Code:

```bash
claude mcp add --transport http documents-http http://127.0.0.1:8080/mcp
```

It listens on this machine only and has **no authentication**. Add authentication and HTTPS before making it reachable from a network.

## Agent service (REST API)

`AgentService` offers the same agent as `ChatApp` to other services. Both use the loop in `Agent`.

```bash
export AGENT_API_TOKEN=$(openssl rand -hex 24)   # your service's own token, not an Anthropic key
java -cp target/document-mcp-server.jar com.example.docs.AgentService        # port 8081
```

Without `AGENT_API_TOKEN` it makes one up and prints it. Set `MCP_SERVER_URL` to use a running HTTP server.

| Endpoint | Purpose |
|---|---|
| `POST /v1/conversations` | Start a conversation |
| `POST /v1/conversations/{id}/messages` | Send a message |
| `GET /v1/conversations/{id}` | History |
| `DELETE /v1/conversations/{id}` | End it |
| `POST /v1/ask` | One question, nothing remembered |
| `GET /v1/documents`, `GET /v1/prompts` | What can be referenced |

```bash
curl -H "Authorization: Bearer $AGENT_API_TOKEN" -H 'Content-Type: application/json' \
  -d '{"text":"Summarize this","documents":["report.pdf"]}' http://127.0.0.1:8081/v1/ask
```

Add `-N -H 'Accept: text/event-stream'` to receive the answer as it is written, as Server-Sent Events: `text` (a piece of the answer), `tool_use`, then `done` (tool calls, stop reason and usage) or `error`.

A message body holds either `text` (with optional `documents`) or `prompt` (`{"name": ..., "arguments": {...}}`).

It listens on this machine only, and keeps conversations in memory. Callers with the token can edit documents and spend API credits.

## Use it in Claude Code

```bash
claude mcp add documents -- "$HOME/Tools/jdk-21.0.13.1+2/Contents/Home/bin/java" -jar "$PWD/target/document-mcp-server.jar"
```

## Inspect it (needs Node.js, installed in `~/Tools`)

```bash
npx @modelcontextprotocol/inspector java -jar target/document-mcp-server.jar
```

## Secrets

No key belongs in the code or in any file of this project. `ant auth login` keeps its credentials in `~/.config/anthropic/`, outside the project, and the SDK finds them there. On a server or in CI, pass `ANTHROPIC_API_KEY` as an environment variable from that platform's secret store. `.gitignore` excludes `.env` files as a safety net.
