package io.tonyblack10.aiplayground.rag.retrieval.postprocess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;

class LlmRelevanceFilterPostProcessorTest {

  private final Query query = new Query("how to configure redis");

  @Test
  void filtersOutDocumentsBelowMinScoreAndSortsByScoreDescending() {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);

    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callResponseSpec);
    when(callResponseSpec.entity(LlmRelevanceFilterPostProcessor.RelevanceScores.class)).thenReturn(
        new LlmRelevanceFilterPostProcessor.RelevanceScores(List.of(
            new LlmRelevanceFilterPostProcessor.ScoredDocument(0, 0.2),
            new LlmRelevanceFilterPostProcessor.ScoredDocument(1, 0.9))));

    Document irrelevant = new Document("doc-0", "irrelevant content", java.util.Map.of());
    Document relevant = new Document("doc-1", "relevant content", java.util.Map.of());

    LlmRelevanceFilterPostProcessor postProcessor = new LlmRelevanceFilterPostProcessor(chatClient, 0.5, 500);
    List<Document> result = postProcessor.process(query, List.of(irrelevant, relevant));

    assertThat(result).extracting(Document::getId).containsExactly("doc-1");
    assertThat(result.get(0).getMetadata()).containsEntry("agenticRerankScore", 0.9);
  }

  @Test
  void failsOpenWhenLlmCallThrows() {
    ChatClient chatClient = mock(ChatClient.class);
    when(chatClient.prompt()).thenThrow(new RuntimeException("model unavailable"));

    Document docA = new Document("doc-0", "content a", java.util.Map.of());
    Document docB = new Document("doc-1", "content b", java.util.Map.of());
    List<Document> input = List.of(docA, docB);

    LlmRelevanceFilterPostProcessor postProcessor = new LlmRelevanceFilterPostProcessor(chatClient, 0.5, 500);
    List<Document> result = postProcessor.process(query, input);

    assertThat(result).isEqualTo(input);
  }

  @Test
  void skipsLlmCallWhenAtMostOneDocument() {
    ChatClient chatClient = mock(ChatClient.class);
    Document onlyDoc = new Document("doc-0", "content", java.util.Map.of());

    LlmRelevanceFilterPostProcessor postProcessor = new LlmRelevanceFilterPostProcessor(chatClient, 0.5, 500);
    List<Document> result = postProcessor.process(query, List.of(onlyDoc));

    assertThat(result).containsExactly(onlyDoc);
  }
}
