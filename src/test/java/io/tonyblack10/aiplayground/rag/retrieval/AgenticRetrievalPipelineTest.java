package io.tonyblack10.aiplayground.rag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.ContentHashDedupPostProcessor;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.LlmRelevanceFilterPostProcessor;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.preretrieval.query.expansion.QueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.retrieval.join.ConcatenationDocumentJoiner;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

class AgenticRetrievalPipelineTest {

  private final VectorStoreRegistry vectorStoreRegistry = mock(VectorStoreRegistry.class);
  private final VectorStore vectorStore = mock(VectorStore.class);
  private final ContentHashDedupPostProcessor dedupPostProcessor = new ContentHashDedupPostProcessor(300);

  private AgenticRetrievalPipeline pipeline(
      AgenticRetrievalProperties properties,
      Optional<QueryTransformer> rewrite,
      Optional<QueryExpander> multiQuery,
      Optional<LlmRelevanceFilterPostProcessor> rerank) {
    return new AgenticRetrievalPipeline(
        vectorStoreRegistry, properties, rewrite, multiQuery,
        new ConcatenationDocumentJoiner(), dedupPostProcessor, rerank);
  }

  @Test
  void allTogglesOffBehavesLikePlainSimilaritySearch() {
    when(vectorStoreRegistry.getStore("simpleVectorStore")).thenReturn(vectorStore);
    Document doc = Document.builder().id("d1").text("content").score(0.8).build();
    when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));

    AgenticRetrievalProperties properties = new AgenticRetrievalProperties();
    properties.getDedup().setEnabled(false);
    AgenticRetrievalPipeline pipeline = pipeline(properties, Optional.empty(), Optional.empty(), Optional.empty());

    List<Document> result = pipeline.retrieve("simpleVectorStore", "how to configure redis", 5, 0.2, null).block();

    assertThat(result).containsExactly(doc);
    verify(vectorStore, times(1)).similaritySearch(any(SearchRequest.class));
  }

  @Test
  void multiQueryEnabledInvokesRetrieverOncePerExpandedQuery() {
    when(vectorStoreRegistry.getStore("simpleVectorStore")).thenReturn(vectorStore);
    Document docA = Document.builder().id("a").text("content a").score(0.9).build();
    Document docB = Document.builder().id("b").text("content b").score(0.8).build();
    when(vectorStore.similaritySearch(any(SearchRequest.class)))
        .thenReturn(List.of(docA))
        .thenReturn(List.of(docB));

    QueryExpander expander = mock(QueryExpander.class);
    when(expander.expand(any(Query.class))).thenReturn(List.of(new Query("variant one"), new Query("variant two")));

    AgenticRetrievalProperties properties = new AgenticRetrievalProperties();
    properties.getMultiQuery().setEnabled(true);
    AgenticRetrievalPipeline pipeline =
        pipeline(properties, Optional.empty(), Optional.of(expander), Optional.empty());

    List<Document> result = pipeline.retrieve("simpleVectorStore", "original query", 5, 0.0, null).block();

    verify(vectorStore, times(2)).similaritySearch(any(SearchRequest.class));
    assertThat(result).extracting(Document::getId).containsExactlyInAnyOrder("a", "b");
  }

  @Test
  void filterExpressionStringIsParsedAndReachesVectorStore() {
    when(vectorStoreRegistry.getStore("simpleVectorStore")).thenReturn(vectorStore);
    when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

    AgenticRetrievalProperties properties = new AgenticRetrievalProperties();
    AgenticRetrievalPipeline pipeline = pipeline(properties, Optional.empty(), Optional.empty(), Optional.empty());

    pipeline.retrieve("simpleVectorStore", "query", 5, 0.0, "source == 'readme.md'").block();

    org.mockito.ArgumentCaptor<SearchRequest> captor = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
    verify(vectorStore).similaritySearch(captor.capture());
    assertThat(captor.getValue().getFilterExpression()).isNotNull();
    assertThat(captor.getValue().getFilterExpression().toString()).contains("readme.md");
  }

  @Test
  void rewriteTransformerIsAppliedBeforeRetrieval() {
    when(vectorStoreRegistry.getStore("simpleVectorStore")).thenReturn(vectorStore);
    when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

    QueryTransformer rewriter = mock(QueryTransformer.class);
    when(rewriter.transform(any(Query.class))).thenReturn(new Query("rewritten query"));

    AgenticRetrievalProperties properties = new AgenticRetrievalProperties();
    AgenticRetrievalPipeline pipeline =
        pipeline(properties, Optional.of(rewriter), Optional.empty(), Optional.empty());

    pipeline.retrieve("simpleVectorStore", "original query", 5, 0.0, null).block();

    org.mockito.ArgumentCaptor<SearchRequest> captor = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
    verify(vectorStore).similaritySearch(captor.capture());
    assertThat(captor.getValue().getQuery()).isEqualTo("rewritten query");
  }
}
