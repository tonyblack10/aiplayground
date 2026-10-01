package io.tonyblack10.aiplayground.rag.filter;

import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Condition;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Operator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Filter for {@code RedisVectorStore}: RediSearch can only filter on the metadata fields declared in
 * the index ({@code app.rag.redis.stores[].metadata-fields}), each with type-specific operators.
 */
public final class RedisStoreFilter extends ConditionFilter {

  /** Indexed metadata field name -> type (TAG, TEXT or NUMERIC). */
  private final Map<String, String> indexedFields;

  public RedisStoreFilter(SearchFilter filter, Map<String, String> indexedFields) {
    super(filter);
    this.indexedFields = indexedFields;
  }

  @Override
  protected void validate(Condition c) {
    String type = indexedFields.get(c.key());
    if (type == null) {
      throw new IllegalArgumentException("Metadata key '" + c.key() + "' is not indexed in this Redis store; "
          + (indexedFields.isEmpty() ? "it has no filterable fields" : "filterable keys: " + indexedFields.keySet()));
    }
    Set<Operator> allowed = operatorsFor(type);
    if (!allowed.contains(c.op())) {
      throw new IllegalArgumentException(
          "Operator " + c.op() + " is not supported on Redis " + type + " field '" + c.key() + "'; use one of " + allowed);
    }
    if (isNumeric(type) && !(c.value() instanceof Number)) {
      throw new IllegalArgumentException("Redis NUMERIC field '" + c.key() + "' requires a number");
    }
  }

  /**
   * Operators RediSearch supports for an indexed field of the given type (TAG, TEXT or NUMERIC) —
   * the single source of truth shared by {@link #validate} and the {@code describeRagFilterSchema} tool.
   */
  static Set<Operator> operatorsFor(String fieldType) {
    return isNumeric(fieldType) ? SearchFilter.NUMERIC_OPERATORS : SearchFilter.STRING_OPERATORS;
  }

  private static boolean isNumeric(String fieldType) {
    return "NUMERIC".equals(fieldType.toUpperCase(Locale.ROOT));
  }
}
