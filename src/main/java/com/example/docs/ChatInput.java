package com.example.docs;

import io.modelcontextprotocol.spec.McpSchema;

import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.DefaultParser;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;
import java.util.List;

/** Reads what the user types: / lists the prompts and @ lists the documents. */
final class ChatInput implements AutoCloseable {

    private final Terminal terminal;
    private final LineReader reader;

    ChatInput(DocumentClient mcp, List<String> docIds, List<McpSchema.Prompt> prompts) throws IOException {
        terminal = TerminalBuilder.terminal();

        // Treat quotes and backslashes as ordinary text, so "what's" works.
        var parser = new DefaultParser();
        parser.setQuoteChars(new char[0]);
        parser.setEscapeChars(new char[0]);

        Completer completer = (lineReader, line, candidates) -> {
            String word = line.word();
            boolean command = line.line().startsWith("/");
            if (command && line.wordIndex() == 0) {
                // The server's prompts, as slash commands.
                prompts.forEach(p -> candidates.add(new Candidate(
                        "/" + p.name(), "/" + p.name(), null, p.description(), null, null, true)));
            } else if (command) {
                // Ask the server which values fit the argument being typed.
                String name = line.words().get(0).substring(1);
                int index = line.wordIndex() - 1;
                String at = word.startsWith("@") ? "@" : "";
                prompts.stream()
                        .filter(p -> p.name().equals(name) && index < p.arguments().size())
                        .findFirst()
                        .ifPresent(p -> mcp
                                .completePromptArgument(name, p.arguments().get(index).name(),
                                        word.substring(at.length()))
                                .forEach(value -> candidates.add(new Candidate(at + value))));
            } else if (word.startsWith("@")) {
                docIds.forEach(id -> candidates.add(new Candidate("@" + id)));
            }
        };

        reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .parser(parser)
                .completer(completer)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();

        // Typing @ inserts it and lists the documents, without having to press Tab.
        reader.getWidgets().put("mention", () -> {
            reader.getBuffer().write("@");
            reader.callWidget(LineReader.LIST_CHOICES);
            return true;
        });
        reader.getKeyMaps().get(LineReader.MAIN).bind(new Reference("mention"), "@");

        // The same for prompts, when / starts the line.
        reader.getWidgets().put("command", () -> {
            boolean start = reader.getBuffer().length() == 0;
            reader.getBuffer().write("/");
            if (start) {
                reader.callWidget(LineReader.LIST_CHOICES);
            }
            return true;
        });
        reader.getKeyMaps().get(LineReader.MAIN).bind(new Reference("command"), "/");
    }

    /** The next line, or null when the user presses Ctrl-C or Ctrl-D. */
    String readLine() {
        try {
            return reader.readLine("> ");
        } catch (UserInterruptException | EndOfFileException e) {
            return null;
        }
    }

    @Override
    public void close() throws IOException {
        terminal.close();
    }
}
