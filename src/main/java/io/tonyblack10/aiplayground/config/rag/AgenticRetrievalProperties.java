package io.tonyblack10.aiplayground.config.rag;

import java.util.List;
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
  private final Auxiliary auxiliary = new Auxiliary();
  private final Cache cache = new Cache();
  private final Profiles profiles = new Profiles();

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

  public Auxiliary getAuxiliary() {
    return auxiliary;
  }

  public Cache getCache() {
    return cache;
  }

  public Profiles getProfiles() {
    return profiles;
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

  /**
   * The chat model used by the LLM-backed stages (rewrite, multi-query expansion, rerank).
   * Deliberately separate from the main chat model: a small, deterministic, low-token-budget
   * model is cheap enough to run per search and doesn't need creativity.
   */
  public static class Auxiliary {

    private String model = "gpt-4.1-nano";
    private int rewriteExpandMaxTokens = 256;
    private int rerankMaxTokens = 512;

    public String getModel() {
      return model;
    }

    public void setModel(String model) {
      this.model = model;
    }

    public int getRewriteExpandMaxTokens() {
      return rewriteExpandMaxTokens;
    }

    public void setRewriteExpandMaxTokens(int rewriteExpandMaxTokens) {
      this.rewriteExpandMaxTokens = rewriteExpandMaxTokens;
    }

    public int getRerankMaxTokens() {
      return rerankMaxTokens;
    }

    public void setRerankMaxTokens(int rerankMaxTokens) {
      this.rerankMaxTokens = rerankMaxTokens;
    }
  }

  /**
   * In-memory cache (Caffeine) for the {@link io.tonyblack10.aiplayground.rag.retrieval.RetrievalProfile#MCP}
   * profile: avoids repeating rewrite/expansion LLM calls and vector-store searches for a query
   * an agent has already asked (common inside a single tool-calling loop). Keyed per store and
   * invalidated whenever that store's documents change.
   */
  public static class Cache {

    private boolean enabled = true;
    private int ttlSeconds = 600;
    private int maxSize = 500;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getTtlSeconds() {
      return ttlSeconds;
    }

    public void setTtlSeconds(int ttlSeconds) {
      this.ttlSeconds = ttlSeconds;
    }

    public int getMaxSize() {
      return maxSize;
    }

    public void setMaxSize(int maxSize) {
      this.maxSize = maxSize;
    }
  }

  /** Per-entry-point overrides of the pipeline's default behavior. */
  public static class Profiles {

    private final Mcp mcp = new Mcp();

    public Mcp getMcp() {
      return mcp;
    }

    /**
     * Applied only to the {@code searchRagDocuments} MCP tool. The caller there is itself an
     * LLM agent that already writes focused queries and may call the tool repeatedly inside its
     * own reasoning loop, so this profile (a) gates the LLM-backed stages behind an adaptive
     * confidence check instead of always running them, and (b) trims what's sent back, since the
     * calling agent pays for the response in its own context window.
     */
    public static class Mcp {

      private double defaultSimilarityThreshold = 0.5;
      private int maxContentChars = 1500;
      private int maxTotalChars = 6000;
      private List<String> metadataKeys = List.of("source", "title", "url");
      private boolean useRewrite = true;
      private boolean useMultiQuery = false;
      private boolean useRerank = false;
      private final Adaptive adaptive = new Adaptive();

      public double getDefaultSimilarityThreshold() {
        return defaultSimilarityThreshold;
      }

      public void setDefaultSimilarityThreshold(double defaultSimilarityThreshold) {
        this.defaultSimilarityThreshold = defaultSimilarityThreshold;
      }

      public int getMaxContentChars() {
        return maxContentChars;
      }

      public void setMaxContentChars(int maxContentChars) {
        this.maxContentChars = maxContentChars;
      }

      public int getMaxTotalChars() {
        return maxTotalChars;
      }

      public void setMaxTotalChars(int maxTotalChars) {
        this.maxTotalChars = maxTotalChars;
      }

      public List<String> getMetadataKeys() {
        return metadataKeys;
      }

      public void setMetadataKeys(List<String> metadataKeys) {
        this.metadataKeys = metadataKeys;
      }

      public boolean isUseRewrite() {
        return useRewrite;
      }

      public void setUseRewrite(boolean useRewrite) {
        this.useRewrite = useRewrite;
      }

      public boolean isUseMultiQuery() {
        return useMultiQuery;
      }

      public void setUseMultiQuery(boolean useMultiQuery) {
        this.useMultiQuery = useMultiQuery;
      }

      public boolean isUseRerank() {
        return useRerank;
      }

      public void setUseRerank(boolean useRerank) {
        this.useRerank = useRerank;
      }

      public Adaptive getAdaptive() {
        return adaptive;
      }

      /**
       * Gate that skips the LLM-backed stages entirely when the plain similarity search
       * against the original query already looks confident, so a well-formed query from the
       * calling agent costs zero extra LLM calls.
       */
      public static class Adaptive {

        private boolean enabled = true;
        private double confidentScore = 0.75;
        private int minHits = 1;

        public boolean isEnabled() {
          return enabled;
        }

        public void setEnabled(boolean enabled) {
          this.enabled = enabled;
        }

        public double getConfidentScore() {
          return confidentScore;
        }

        public void setConfidentScore(double confidentScore) {
          this.confidentScore = confidentScore;
        }

        public int getMinHits() {
          return minHits;
        }

        public void setMinHits(int minHits) {
          this.minHits = minHits;
        }
      }
    }
  }
}
