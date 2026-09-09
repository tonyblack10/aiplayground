package io.tonyblack10.aiplayground.rag.retrieval.postprocess;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;

/**
 * Filters/scores retrieved documents for relevance to the query using a single batched
 * LLM call (not one call per document, to bound latency), keeping only documents that
 * score at or above {@code minScore}.
 *
 * <p>The original vector-similarity score ({@link Document#getScore()}) is left intact;
 * the LLM relevance score is stashed under the {@code agenticRerankScore} metadata key
 * since the two scores are on different scales.
 *
 * <p>Fails open: any error talking to the LLM or parsing its response logs a warning and
 * returns the input documents unfiltered, so rerank never blocks a search.
 */
public class LlmRelevanceFilterPostProcessor implements DocumentPostProcessor {

  private static final Logger log = LoggerFactory.getLogger(LlmRelevanceFilterPostProcessor.class);

  private static final String METADATA_KEY = "agenticRerankScore";

  private final ChatClient chatClient;
  private final double minScore;
  private final int maxContentChars;

  public LlmRelevanceFilterPostProcessor(ChatClient chatClient, double minScore, int maxContentChars) {
    this.chatClient = chatClient;
    this.minScore = minScore;
    this.maxContentChars = maxContentChars;
  }

  @Override
  public List<Document> process(Query query, List<Document> documents) {
    if (documents.size() <= 1) {
      return documents;
    }
    try {
      RelevanceScores scores = chatClient.prompt()
          .user(user -> user.text(buildPrompt(query.text(), documents)))
          .call()
          .entity(RelevanceScores.class);

      if (scores == null || scores.scores() == null) {
        log.warn("LLM relevance rerank returned no scores, returning documents unfiltered");
        return documents;
      }

      Map<Integer, Double> scoreByIndex = scores.scores().stream()
          .collect(java.util.stream.Collectors.toMap(ScoredDocument::index, ScoredDocument::score, (a, b) -> a));

      List<Document> filtered = new ArrayList<>();
      for (int i = 0; i < documents.size(); i++) {
        Double score = scoreByIndex.get(i);
        if (score != null && score >= minScore) {
          filtered.add(documents.get(i).mutate().metadata(METADATA_KEY, score).build());
        }
      }
      filtered.sort(Comparator.comparingDouble(
          (Document d) -> (Double) d.getMetadata().get(METADATA_KEY)).reversed());
      return filtered;
    } catch (Exception e) {
      log.warn("LLM relevance rerank failed, returning documents unfiltered", e);
      return documents;
    }
  }

  private String buildPrompt(String queryText, List<Document> documents) {
    StringBuilder sb = new StringBuilder();
    sb.append("""
        You are grading how relevant each candidate document is to a search query.
        For each document, assign a relevance score from 0.0 (irrelevant) to 1.0 (highly relevant).
        Return a score for every document listed below, referencing it by its index.

        Query: """).append(queryText).append("\n\n");
    for (int i = 0; i < documents.size(); i++) {
      String content = documents.get(i).getText();
      if (content != null && content.length() > maxContentChars) {
        content = content.substring(0, maxContentChars);
      }
      sb.append("Document [").append(i).append("]:\n").append(content).append("\n\n");
    }
    return sb.toString();
  }

  record RelevanceScores(List<ScoredDocument> scores) {}

  record ScoredDocument(int index, double score) {}
}
