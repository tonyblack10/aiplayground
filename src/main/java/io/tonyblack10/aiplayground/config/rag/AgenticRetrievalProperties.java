package io.tonyblack10.aiplayground.config.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binds the Agentic RAG retrieval pipeline configuration from {@code app.rag.agentic}.
 *
 * <p>Each stage can be toggled independently since the LLM-backed stages
 * (query rewrite, multi-query expansion, LLM-based rerank) each add latency/cost
 * per search call, and {@code searchRagDocuments} can be invoked many times inside
 * another agent's tool-calling loop.
 */
@ConfigurationProperties(prefix = "app.rag.agentic")
public class AgenticRetrievalProperties {

  private final QueryRewrite queryRewrite = new QueryRewrite();
  private final MultiQuery multiQuery = new MultiQuery();
  private final Dedup dedup = new Dedup();
  private final Rerank rerank = new Rerank();
  private final EmptyContext emptyContext = new EmptyContext();

  public QueryRewrite getQueryRewrite() {
    return queryRewrite;
  }

  public MultiQuery getMultiQuery() {
    return multiQuery;
  }

  public Dedup getDedup() {
    return dedup;
  }

  public Rerank getRerank() {
    return rerank;
  }

  public EmptyContext getEmptyContext() {
    return emptyContext;
  }

  /** One LLM call per search to rewrite the query for better vector-store recall/precision. */
  public static class QueryRewrite {

    private boolean enabled = true;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }
  }

  /** N extra LLM calls + N retrievals per search; off by default due to cost/latency. */
  public static class MultiQuery {

    private boolean enabled = false;
    private int count = 3;
    private boolean includeOriginal = true;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getCount() {
      return count;
    }

    public void setCount(int count) {
      this.count = count;
    }

    public boolean isIncludeOriginal() {
      return includeOriginal;
    }

    public void setIncludeOriginal(boolean includeOriginal) {
      this.includeOriginal = includeOriginal;
    }
  }

  /** Local, no LLM call; collapses near-duplicate chunks under different document ids. */
  public static class Dedup {

    private boolean enabled = true;
    private int hashPrefixChars = 300;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getHashPrefixChars() {
      return hashPrefixChars;
    }

    public void setHashPrefixChars(int hashPrefixChars) {
      this.hashPrefixChars = hashPrefixChars;
    }
  }

  /** One batched LLM call per search to filter/score document relevance; off by default. */
  public static class Rerank {

    private boolean enabled = false;
    private double minScore = 0.5;
    private int maxContentChars = 500;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public double getMinScore() {
      return minScore;
    }

    public void setMinScore(double minScore) {
      this.minScore = minScore;
    }

    public int getMaxContentChars() {
      return maxContentChars;
    }

    public void setMaxContentChars(int maxContentChars) {
      this.maxContentChars = maxContentChars;
    }
  }

  /** Chat path only: whether to let the LLM answer ungrounded when nothing relevant is found. */
  public static class EmptyContext {

    private boolean allowEmpty = false;

    public boolean isAllowEmpty() {
      return allowEmpty;
    }

    public void setAllowEmpty(boolean allowEmpty) {
      this.allowEmpty = allowEmpty;
    }
  }
}
