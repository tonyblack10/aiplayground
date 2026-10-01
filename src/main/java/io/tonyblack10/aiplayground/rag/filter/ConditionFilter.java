package io.tonyblack10.aiplayground.rag.filter;

import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Condition;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Logic;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.regex.Pattern;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op;

/**
 * Base {@link VectorStoreFilter} built from a {@link SearchFilter}. Applies the rules every store
 * needs — keys and values reach SpEL (Simple), JSONPath (pgvector) and RediSearch queries — and lets
 * each store add its own restrictions through {@link #validate(Condition)}.
 */
public abstract class ConditionFilter implements VectorStoreFilter {

  private static final int MAX_CONDITIONS = 10;
  private static final int MAX_LIST_VALUES = 50;
  private static final int MAX_STRING_LENGTH = 256;
  private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

  private final SearchFilter filter;

  protected ConditionFilter(SearchFilter filter) {
    this.filter = filter;
  }

  /** Store-specific checks, run after the common ones. */
  protected void validate(Condition condition) {
  }

  @Override
  public Op toExpression(FilterExpressionBuilder b) {
    List<Condition> conditions = filter.conditions();
    if (conditions == null || conditions.isEmpty() || conditions.size() > MAX_CONDITIONS) {
      throw new IllegalArgumentException("Filter must have between 1 and " + MAX_CONDITIONS + " conditions");
    }
    List<Op> ops = new ArrayList<>(conditions.size());
    for (Condition condition : conditions) {
      validateCommon(condition);
      validate(condition);
      ops.add(toOp(b, condition));
    }
    BinaryOperator<Op> combiner = filter.logic() == Logic.OR ? b::or : b::and;
    return ops.stream().reduce(combiner).orElseThrow();
  }

  private Op toOp(FilterExpressionBuilder b, Condition c) {
    return switch (c.op()) {
      case EQ -> b.eq(c.key(), c.value());
      case NE -> b.ne(c.key(), c.value());
      case GT -> b.gt(c.key(), c.value());
      case GTE -> b.gte(c.key(), c.value());
      case LT -> b.lt(c.key(), c.value());
      case LTE -> b.lte(c.key(), c.value());
      case IN -> b.in(c.key(), listValue(c));
      case NIN -> b.nin(c.key(), listValue(c));
    };
  }

  private void validateCommon(Condition c) {
    if (c == null || c.key() == null || !KEY_PATTERN.matcher(c.key()).matches()) {
      throw new IllegalArgumentException("Invalid filter key " + (c == null ? null : "'" + c.key() + "'")
          + ": use 1-64 letters, digits or '_', not starting with a digit");
    }
    if (c.op() == null) {
      throw new IllegalArgumentException("Missing operator for filter key '" + c.key() + "'");
    }
    switch (c.op()) {
      case IN, NIN -> {
        if (!(c.value() instanceof List<?> list) || list.isEmpty() || list.size() > MAX_LIST_VALUES) {
          throw new IllegalArgumentException(
              c.op() + " on '" + c.key() + "' requires an array of 1-" + MAX_LIST_VALUES + " values");
        }
        list.forEach(v -> requireScalar(c, v));
      }
      case GT, GTE, LT, LTE -> {
        if (!(c.value() instanceof Number)) {
          throw new IllegalArgumentException(c.op() + " on '" + c.key() + "' requires a number");
        }
      }
      case EQ, NE -> requireScalar(c, c.value());
    }
  }

  private static void requireScalar(Condition c, Object value) {
    boolean valid = value instanceof Number || value instanceof Boolean
        || (value instanceof String s && s.length() <= MAX_STRING_LENGTH);
    if (!valid) {
      throw new IllegalArgumentException("Invalid value for filter key '" + c.key()
          + "': expected a string (max " + MAX_STRING_LENGTH + " chars), number or boolean");
    }
  }

  @SuppressWarnings("unchecked")
  private static List<Object> listValue(Condition c) {
    return (List<Object>) c.value();
  }
}
