package io.tonyblack10.aiplayground.rag.filter;

/** Filter for {@code PgVectorStore}: supports every operator on any key of the JSONB metadata column. */
public final class PgVectorStoreFilter extends ConditionFilter {

  public PgVectorStoreFilter(SearchFilter filter) {
    super(filter);
  }
}
