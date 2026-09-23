package io.tonyblack10.aiplayground.rag.retrieval.postprocess;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;

/**
 * Collapses near-duplicate document chunks that carry different ids (e.g. overlapping
 * chunk boundaries, or the same content re-ingested from two sources).
 *
 * <p>Runs after {@code ConcatenationDocumentJoiner}, which already dedups by exact
 * document id and sorts by score descending, so this only needs to catch different-id,
 * near-identical content — it keeps the first (highest-scored) occurrence of each
 * normalized content prefix. No LLM call; safe to leave always-on.
 */
public class ContentHashDedupPostProcessor implements DocumentPostProcessor {

  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private final int hashPrefixChars;

  public ContentHashDedupPostProcessor(int hashPrefixChars) {
    this.hashPrefixChars = hashPrefixChars;
  }

  @Override
  public List<Document> process(Query query, List<Document> documents) {
    Set<String> seen = new HashSet<>();
    List<Document> result = new ArrayList<>();
    for (Document document : documents) {
      String text = document.getText();
      String key = text == null ? "" : normalize(text);
      if (seen.add(key)) {
        result.add(document);
      }
    }
    return result;
  }

  private String normalize(String text) {
    String normalized = WHITESPACE.matcher(text.strip().toLowerCase(Locale.ROOT)).replaceAll(" ");
    return normalized.substring(0, Math.min(normalized.length(), hashPrefixChars));
  }
}
