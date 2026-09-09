package io.tonyblack10.aiplayground.rag.retrieval.postprocess;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;

class ContentHashDedupPostProcessorTest {

  private final ContentHashDedupPostProcessor postProcessor = new ContentHashDedupPostProcessor(300);
  private final Query query = new Query("example query");

  @Test
  void collapsesNearDuplicateContentUnderDifferentIds() {
    Document highestScored = Document.builder()
        .id("doc-1").text("  Spring AI makes RAG easy.  ").score(0.9).build();
    Document nearDuplicate = Document.builder()
        .id("doc-2").text("spring ai makes rag easy.").score(0.5).build();
    Document distinct = Document.builder()
        .id("doc-3").text("A completely different chunk of content.").score(0.7).build();

    List<Document> result = postProcessor.process(query, List.of(highestScored, nearDuplicate, distinct));

    assertThat(result).extracting(Document::getId).containsExactly("doc-1", "doc-3");
  }

  @Test
  void keepsFirstOccurrenceWhenInputIsAlreadyScoreSorted() {
    Document first = Document.builder().id("a").text("duplicate content").score(0.9).build();
    Document second = Document.builder().id("b").text("duplicate content").score(0.9).build();

    List<Document> result = postProcessor.process(query, List.of(first, second));

    assertThat(result).extracting(Document::getId).containsExactly("a");
  }

  @Test
  void preservesOrderAndKeepsDistinctDocuments() {
    Document doc1 = new Document("id-1", "first", Map.of());
    Document doc2 = new Document("id-2", "second", Map.of());

    List<Document> result = postProcessor.process(query, List.of(doc1, doc2));

    assertThat(result).containsExactly(doc1, doc2);
  }
}
