package io.tonyblack10.aiplayground.rag.filter;

/** Filter for the in-memory {@code SimpleVectorStore}: supports every operator on any metadata key. */
public final class SimpleStoreFilter extends ConditionFilter {

  public SimpleStoreFilter(SearchFilter filter) {
    super(filter);
  }
}
