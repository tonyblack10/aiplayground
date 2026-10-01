package io.tonyblack10.aiplayground.rag.filter;

import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Condition;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Operator;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Filter for {@code RedisVectorStore}: RediSearch can only filter on the metadata fields declared in
 * the index ({@code app.rag.redis.stores[].metadata-fields}), each with type-specific operators.
 */
public final class RedisStoreFilter extends ConditionFilter {

  private static final Set<Operator> TAG_TEXT_OPERATORS = EnumSet.of(Operator.EQ, Operator.NE, Operator.IN, Operator.NIN);
  private static final Set<Operator> NUMERIC_OPERATORS =
      EnumSet.of(Operator.EQ, Operator.NE, Operator.GT, Operator.GTE, Operator.LT, Operator.LTE);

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
    boolean numeric = "NUMERIC".equals(type.toUpperCase(Locale.ROOT));
    Set<Operator> allowed = numeric ? NUMERIC_OPERATORS : TAG_TEXT_OPERATORS;
    if (!allowed.contains(c.op())) {
      throw new IllegalArgumentException(
          "Operator " + c.op() + " is not supported on Redis " + type + " field '" + c.key() + "'; use one of " + allowed);
    }
    if (numeric && !(c.value() instanceof Number)) {
      throw new IllegalArgumentException("Redis NUMERIC field '" + c.key() + "' requires a number");
    }
  }
}
