package io.tonyblack10.aiplayground.rag.retrieval;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;
import org.springframework.util.StringUtils;

/**
 * Merges query rewrite and multi-query expansion into a single LLM call. Used by
 * {@link AgenticRetrievalPipeline} for the {@link RetrievalProfile#MCP} profile, in place of
 * running a {@code RewriteQueryTransformer} and a {@code MultiQueryExpander} sequentially when
 * both stages would otherwise fire for the same search — saves one LLM call and one round-trip
 * of latency per search.
 *
 * <p>Fails open: any error talking to the LLM or parsing its response logs a warning and
 * returns the original query unchanged.
 */
public class RewriteAndExpandQueryExpander {

  private static final Logger log = LoggerFactory.getLogger(RewriteAndExpandQueryExpander.class);

  private final ChatClient chatClient;
  private final int numberOfVariants;

  public RewriteAndExpandQueryExpander(ChatClient chatClient, int numberOfVariants) {
    this.chatClient = chatClient;
    this.numberOfVariants = numberOfVariants;
  }

  /** Returns the rewritten query followed by up to {@code numberOfVariants} additional variants. */
  public List<Query> expand(Query query) {
    try {
      Result result = chatClient.prompt()
          .user(user -> user.text(buildPrompt(query.text())))
          .call()
          .entity(Result.class);

      if (result == null || !StringUtils.hasText(result.rewritten())) {
        log.warn("Rewrite+expand returned no usable result, using the original query unchanged");
        return List.of(query);
      }

      List<Query> queries = new ArrayList<>();
      queries.add(query.mutate().text(result.rewritten()).build());
      if (result.variants() != null) {
        result.variants().stream()
            .filter(StringUtils::hasText)
            .limit(numberOfVariants)
            .forEach(variant -> queries.add(query.mutate().text(variant).build()));
      }
      return queries;
    } catch (Exception e) {
      log.warn("Rewrite+expand failed, using the original query unchanged", e);
      return List.of(query);
    }
  }

  private String buildPrompt(String queryText) {
    return """
        You are an expert at information retrieval and search optimization.
        Given a user query for a vector store search, do two things in a single response:
        1. Rewrite the query to be clear, concise and specific, removing irrelevant information.
        2. Generate %d additional variants that cover different perspectives or aspects of the
           same underlying question, to widen the search.

        Original query: %s
        """.formatted(numberOfVariants, queryText);
  }

  record Result(String rewritten, List<String> variants) {}
}
