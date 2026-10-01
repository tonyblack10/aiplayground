package io.tonyblack10.aiplayground.rag.filter;

import java.util.List;

/**
 * Describes the metadata filter capabilities of one vector store, returned by the MCP
 * {@code describeRagFilterSchema} tool so a caller can learn a store's filterable fields and their
 * operators before building a {@link SearchFilter} for {@code searchRagDocuments}.
 */
public record FilterSchema(
    String storeId,
    String storeType,
    /** True when any metadata key is accepted (Simple/PgVector); false when only {@link #fields} are (Redis). */
    boolean openSchema,
    String notes,
    List<FieldSchema> fields) {

  public record FieldSchema(
      String name,
      /** STRING, NUMBER or BOOLEAN. */
      String valueType,
      List<SearchFilter.Operator> operators,
      String description) {
  }
}
