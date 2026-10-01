package io.tonyblack10.aiplayground.rag.filter;

import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

/** A metadata filter targeting a specific vector store backend. */
public interface VectorStoreFilter {

  /** Builds this filter with {@code builder}, validating it against the target store's capabilities. */
  FilterExpressionBuilder.Op toExpression(FilterExpressionBuilder builder);

  default ValidatedFilter toValidatedFilter() {
    return ValidatedFilter.of(toExpression(new FilterExpressionBuilder()).build());
  }
}
