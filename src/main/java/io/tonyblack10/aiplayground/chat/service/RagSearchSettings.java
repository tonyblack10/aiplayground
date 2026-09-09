package io.tonyblack10.aiplayground.chat.service;

/**
 * RAG search parameters for a single chat turn. {@code topK}/{@code similarityThreshold}
 * are left {@code null} when the caller doesn't specify them, so {@code ChatService}
 * falls back to Spring AI's own {@code SearchRequest} defaults.
 */
public record RagSearchSettings(String storeId, Integer topK, Double similarityThreshold, String filterExpression) {
}
