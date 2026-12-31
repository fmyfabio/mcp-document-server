package com.example.docs;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** In-memory documents. Edits last only while the server is running. */
final class DocumentStore {

    private final Map<String, String> docs = new LinkedHashMap<>();

    DocumentStore() {
        docs.put("deposition.md", "This deposition covers the testimony of Angela Smith, P.E.");
        docs.put("report.pdf", "The report details the state of a 20m condenser tower.");
        docs.put("financials.docx", "These financials outline the project's budget and expenditures");
        docs.put("outlook.pdf", "This document presents the projected future performance of the system");
        docs.put("plan.md", "The plan outlines the steps for the project's implementation.");
        docs.put("spec.txt", "These specifications define the technical requirements for the equipment");
    }

    synchronized List<String> ids() {
        return List.copyOf(docs.keySet());
    }

    synchronized String read(String docId) {
        String content = docs.get(docId);
        if (content == null) {
            throw new IllegalArgumentException("Doc with id " + docId + " not found");
        }
        return content;
    }

    /** Replaces every occurrence of oldText, which must be present. */
    synchronized void edit(String docId, String oldText, String newText) {
        String content = read(docId);
        if (oldText.isEmpty() || !content.contains(oldText)) {
            throw new IllegalArgumentException("Text to replace was not found in " + docId);
        }
        docs.put(docId, content.replace(oldText, newText));
    }
}
