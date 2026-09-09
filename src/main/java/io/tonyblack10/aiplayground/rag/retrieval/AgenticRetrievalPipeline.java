package io.tonyblack10.aiplayground.rag.retrieval;

import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.ContentHashDedupPostProcessor;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.LlmRelevanceFilterPostProcessor;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.preretrieval.query.expansion.QueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.retrieval.join.ConcatenationDocumentJoiner;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionTextParser;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Shared Agentic RAG retrieval orchestrator, reused by both the MCP
 * {@code searchRagDocuments} tool (via {@code DocumentManagementService.semanticSearch})
 * and the main chat flow (via {@code ChatService}), so both surfaces see identical
 * retrieval quality: query rewrite -> query expansion -> vector-store retrieval ->
 * join/dedup -> optional relevance rerank.
 *
 * <p>{@link VectorStoreDocumentRetriever}, {@link RetrievalAugmentationAdvisor}, and
 * {@link Query} are cheap allocation-only objects with no I/O at construction, so they're
 * built fresh per call to carry the per-request {@code storeId}/{@code topK}/
 * {@code similarityThreshold}/{@code filterExpression}. Only the LLM-backed stages
 * (query rewrite, multi-query expansion, rerank) are kept as startup singletons.
 */
@Service
public class AgenticRetrievalPipeline {

  private final VectorStoreRegistry vectorStoreRegistry;
  private final AgenticRetrievalProperties properties;
  private final Optional<QueryTransformer> rewriteQueryTransformer;
  private final Optional<QueryExpander> multiQueryExpander;
  private final ConcatenationDocumentJoiner documentJoiner;
  private final ContentHashDedupPostProcessor dedupPostProcessor;
  private final Optional<LlmRelevanceFilterPostProcessor> rerankPostProcessor;

  public AgenticRetrievalPipeline(
      VectorStoreRegistry vectorStoreRegistry,
      AgenticRetrievalProperties properties,
      Optional<QueryTransformer> rewriteQueryTransformer,
      Optional<QueryExpander> multiQueryExpander,
      ConcatenationDocumentJoiner documentJoiner,
      ContentHashDedupPostProcessor dedupPostProcessor,
      Optional<LlmRelevanceFilterPostProcessor> rerankPostProcessor) {
    this.vectorStoreRegistry = vectorStoreRegistry;
    this.properties = properties;
    this.rewriteQueryTransformer = rewriteQueryTransformer;
    this.multiQueryExpander = multiQueryExpander;
    this.documentJoiner = documentJoiner;
    this.dedupPostProcessor = dedupPostProcessor;
    this.rerankPostProcessor = rerankPostProcessor;
  }

  /** Used by {@code DocumentManagementService.semanticSearch} (MCP tool + admin search panel). */
  public Mono<List<Document>> retrieve(
      String storeId, String queryText, int topK, double similarityThreshold, String filterExpression) {
    return Mono
        .fromCallable(() -> retrieveBlocking(storeId, queryText, topK, similarityThreshold, filterExpression))
        .subscribeOn(Schedulers.boundedElastic());
  }

  private List<Document> retrieveBlocking(
      String storeId, String queryText, int topK, double similarityThreshold, String filterExpression) {
    VectorStore store = vectorStoreRegistry.getStore(storeId);
    DocumentRetriever retriever = buildRetriever(store, topK, similarityThreshold, filterExpression);

    Query original = new Query(queryText);
    Query transformed = rewriteQueryTransformer.map(t -> t.transform(original)).orElse(original);
    List<Query> expanded = multiQueryExpander.map(e -> e.expand(transformed)).orElse(List.of(transformed));

    Map<Query, List<List<Document>>> perQuery = new LinkedHashMap<>();
    for (Query query : expanded) {
      perQuery.put(query, List.of(retriever.retrieve(query)));
    }
    List<Document> joined = documentJoiner.join(perQuery);

    List<Document> deduped = properties.getDedup().isEnabled()
        ? dedupPostProcessor.process(original, joined)
        : joined;
    return rerankPostProcessor.map(r -> r.process(original, deduped)).orElse(deduped);
  }

  /** Used by {@code ChatService} to build a per-request RAG advisor for the chat flow. */
  public RetrievalAugmentationAdvisor buildAdvisor(
      String storeId, int topK, double similarityThreshold, String filterExpression) {
    VectorStore store = vectorStoreRegistry.getStore(storeId);
    DocumentRetriever retriever = buildRetriever(store, topK, similarityThreshold, filterExpression);

    RetrievalAugmentationAdvisor.Builder builder = RetrievalAugmentationAdvisor.builder()
        .documentRetriever(retriever)
        .documentJoiner(documentJoiner)
        .queryAugmenter(ContextualQueryAugmenter.builder()
            .allowEmptyContext(properties.getEmptyContext().isAllowEmpty())
            .build());

    rewriteQueryTransformer.ifPresent(builder::queryTransformers);
    multiQueryExpander.ifPresent(builder::queryExpander);

    List<DocumentPostProcessor> postProcessors = new ArrayList<>();
    if (properties.getDedup().isEnabled()) {
      postProcessors.add(dedupPostProcessor);
    }
    rerankPostProcessor.ifPresent(postProcessors::add);
    builder.documentPostProcessors(postProcessors);

    return builder.build();
  }

  private DocumentRetriever buildRetriever(
      VectorStore store, int topK, double similarityThreshold, String filterExpression) {
    VectorStoreDocumentRetriever.Builder builder = VectorStoreDocumentRetriever.builder()
        .vectorStore(store)
        .topK(topK)
        .similarityThreshold(similarityThreshold);
    if (StringUtils.hasText(filterExpression)) {
      builder.filterExpression(new FilterExpressionTextParser().parse(filterExpression));
    }
    return builder.build();
  }
}
