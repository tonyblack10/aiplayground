package io.tonyblack10.aiplayground.rag.filter;

import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Store-agnostic, structured metadata filter received by the {@code searchRagDocuments} MCP tool.
 * It is mapped to the {@link VectorStoreFilter} of the target store, which validates it against
 * that store's capabilities before building the filter expression.
 */
public record SearchFilter(
    @ToolParam(required = false, description = "How conditions are combined: AND (default) or OR")
    Logic logic,
    @ToolParam(description = "Metadata conditions (1-10)")
    List<Condition> conditions) {

  public enum Logic { AND, OR }

  public enum Operator { EQ, NE, GT, GTE, LT, LTE, IN, NIN }

  public record Condition(
      @ToolParam(description = "Metadata key, e.g. 'source' (letters, digits and '_' only)")
      String key,
      @ToolParam(description = "Comparison operator")
      Operator op,
      @ToolParam(description = "A string, number or boolean; an array of them for IN/NIN; a number for GT/GTE/LT/LTE")
      Object value) {
  }
}
