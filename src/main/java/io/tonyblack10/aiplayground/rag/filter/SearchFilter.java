package io.tonyblack10.aiplayground.rag.filter;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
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

  /** Operators appropriate for a string-valued field: equality/membership, no ordering. */
  public static final Set<Operator> STRING_OPERATORS = EnumSet.of(Operator.EQ, Operator.NE, Operator.IN, Operator.NIN);

  /** Operators appropriate for a numeric-valued field, including range comparisons. */
  public static final Set<Operator> NUMERIC_OPERATORS =
      EnumSet.of(Operator.EQ, Operator.NE, Operator.GT, Operator.GTE, Operator.LT, Operator.LTE);

  /** Every operator the filter model supports, in declaration order. */
  public static final List<Operator> ALL_OPERATORS = List.of(Operator.values());

  public record Condition(
      @ToolParam(description = "Metadata key, e.g. 'source' (letters, digits and '_' only)")
      String key,
      @ToolParam(description = "Comparison operator")
      Operator op,
      @ToolParam(description = "A string, number or boolean; an array of them for IN/NIN; a number for GT/GTE/LT/LTE")
      Object value) {
  }
}
