package io.tonyblack10.aiplayground.rag.filter;

import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionTextParser;

/**
 * A metadata filter that has already been parsed/validated, ready to hand to a vector store.
 * {@code canonical} is a stable textual form used for logging and as part of the MCP cache key.
 */
public record ValidatedFilter(Filter.Expression expression, String canonical) {

  private static final int MAX_EXPRESSION_LENGTH = 1000;

  /** Wraps an expression built programmatically (e.g. by a {@link VectorStoreFilter}). */
  public static ValidatedFilter of(Filter.Expression expression) {
    return new ValidatedFilter(expression, expression.toString());
  }

  /**
   * Parses a portable filter expression string (e.g. {@code source == 'readme.md'}) typed in the
   * chat/admin UI. Returns {@code null} for a blank input.
   */
  public static ValidatedFilter parse(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    String stripped = text.strip();
    if (stripped.length() > MAX_EXPRESSION_LENGTH) {
      throw new IllegalArgumentException(
          "Filter expression is too long (max " + MAX_EXPRESSION_LENGTH + " characters)");
    }
    try {
      return new ValidatedFilter(new FilterExpressionTextParser().parse(stripped), stripped);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("Invalid filter expression: " + stripped, e);
    }
  }
}
