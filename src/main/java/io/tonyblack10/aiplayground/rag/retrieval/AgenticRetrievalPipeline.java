package io.tonyblack10.aiplayground.rag.retrieval;

import io.micrometer.core.instrument.MeterRegistry;
import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import io.tonyblack10.aiplayground.rag.filter.ValidatedFilter;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.ContentHashDedupPostProcessor;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.LlmRelevanceFilterPostProcessor;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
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
 * {@code similarityThreshold}/{@link ValidatedFilter}. Only the LLM-backed stages
 * (query rewrite, multi-query expansion, rerank) are kept as startup singletons.
 *
 * <p>{@link #retrieve(RetrievalProfile, String, String, int, double, String)} additionally
 * accepts a {@link RetrievalProfile}. The {@link RetrievalProfile#MCP} profile, used only by
 * {@code searchRagDocuments}, adds an adaptive gate that skips the LLM-backed stages when a
 * plain similarity search against the caller's own query already looks confident, and caches
 * results per store in Redis (see {@link RedisMcpResultCache}) — since that caller is itself an
 * LLM agent that already writes focused queries and may invoke the tool repeatedly inside its
 * own reasoning loop. The chat flow ({@link #buildAdvisor}) and the admin search panel keep the
 * original, always-run-what's-enabled behavior.
 */
@Service
public class AgenticRetrievalPipeline {

  private static final Logger log = LoggerFactory.getLogger(AgenticRetrievalPipeline.class);

  private final VectorStoreRegistry vectorStoreRegistry;
  private final AgenticRetrievalProperties properties;
  private final Optional<QueryTransformer> rewriteQueryTransformer;
  private final Optional<QueryExpander> multiQueryExpander;
  private final Optional<RewriteAndExpandQueryExpander> mergedExpander;
  private final ConcatenationDocumentJoiner documentJoiner;
  private final ContentHashDedupPostProcessor dedupPostProcessor;
  private final Optional<LlmRelevanceFilterPostProcessor> rerankPostProcessor;
  private final MeterRegistry meterRegistry;
  private final RedisMcpResultCache mcpResultCache;

  public AgenticRetrievalPipeline(
      VectorStoreRegistry vectorStoreRegistry,
      AgenticRetrievalProperties properties,
      Optional<QueryTransformer> rewriteQueryTransformer,
      Optional<QueryExpander> multiQueryExpander,
      Optional<RewriteAndExpandQueryExpander> mergedExpander,
      ConcatenationDocumentJoiner documentJoiner,
      ContentHashDedupPostProcessor dedupPostProcessor,
      Optional<LlmRelevanceFilterPostProcessor> rerankPostProcessor,
      MeterRegistry meterRegistry,
      RedisMcpResultCache mcpResultCache) {
    this.vectorStoreRegistry = vectorStoreRegistry;
    this.properties = properties;
    this.rewriteQueryTransformer = rewriteQueryTransformer;
    this.multiQueryExpander = multiQueryExpander;
    this.mergedExpander = mergedExpander;
    this.documentJoiner = documentJoiner;
    this.dedupPostProcessor = dedupPostProcessor;
    this.rerankPostProcessor = rerankPostProcessor;
    this.meterRegistry = meterRegistry;
    this.mcpResultCache = mcpResultCache;
  }

  /** Used by {@code DocumentManagementService.semanticSearch} for the admin search panel. */
  public Mono<List<Document>> retrieve(
      String storeId, String queryText, int topK, double similarityThreshold, ValidatedFilter filter) {
    return retrieve(RetrievalProfile.DEFAULT, storeId, queryText, topK, similarityThreshold, filter);
  }

  /** Used by {@code DocumentManagementService.semanticSearch}, on behalf of a specific caller profile. */
  public Mono<List<Document>> retrieve(
      RetrievalProfile profile, String storeId, String queryText, int topK,
      double similarityThreshold, ValidatedFilter filter) {
    return Mono
        .fromCallable(() -> retrieveBlocking(profile, storeId, queryText, topK, similarityThreshold, filter))
        .subscribeOn(Schedulers.boundedElastic());
  }

  /** Drops all cached {@link RetrievalProfile#MCP} results for a store; call after it's mutated. */
  public void invalidateStoreCache(String storeId) {
    mcpResultCache.invalidateStore(storeId);
  }

  private List<Document> retrieveBlocking(
      RetrievalProfile profile, String storeId, String queryText, int topK,
      double similarityThreshold, ValidatedFilter filter) {
    log.debug("Retrieval start: profile={} storeId={} topK={} similarityThreshold={} filter={} query='{}'",
        profile, storeId, topK, similarityThreshold, filter == null ? null : filter.canonical(), queryText);
    VectorStore store = vectorStoreRegistry.getStore(storeId);
    DocumentRetriever retriever = buildRetriever(store, topK, similarityThreshold, filter);
    Query original = new Query(queryText);

    if (profile == RetrievalProfile.MCP) {
      return retrieveMcpProfile(storeId, retriever, original, topK, similarityThreshold, filter);
    }
    return retrieveDefaultProfile(retriever, original, topK);
  }

  /** Original, always-run-what's-enabled behavior: used by the admin search panel and chat's {@link #buildAdvisor}. */
  private List<Document> retrieveDefaultProfile(DocumentRetriever retriever, Query original, int topK) {
    Query transformed = rewriteQueryTransformer.map(t -> t.transform(original)).orElse(original);
    log.debug("Default profile: rewrite {} -> '{}'",
        rewriteQueryTransformer.isPresent() ? "ran" : "skipped (no transformer configured)", transformed.text());

    List<Query> expanded = multiQueryExpander.map(e -> e.expand(transformed)).orElse(List.of(transformed));
    log.debug("Default profile: expansion produced {} quer{}",
        expanded.size(), expanded.size() == 1 ? "y" : "ies");

    Map<Query, List<List<Document>>> perQuery = new LinkedHashMap<>();
    for (Query query : expanded) {
      List<Document> retrieved = retriever.retrieve(query);
      log.debug("Default profile: retrieved {} document(s) for query '{}'", retrieved.size(), query.text());
      perQuery.put(query, List.of(retrieved));
    }
    List<Document> joined = documentJoiner.join(perQuery);
    log.debug("Default profile: joined into {} document(s)", joined.size());

    List<Document> deduped = properties.getDedup().isEnabled()
        ? dedupPostProcessor.process(original, joined)
        : joined;
    if (properties.getDedup().isEnabled()) {
      log.debug("Default profile: dedup {} -> {} document(s)", joined.size(), deduped.size());
    }
    List<Document> reranked = rerankPostProcessor.map(r -> r.process(original, deduped)).orElse(deduped);
    if (rerankPostProcessor.isPresent()) {
      log.debug("Default profile: rerank {} -> {} document(s)", deduped.size(), reranked.size());
    }
    List<Document> result = limitToTopK(reranked, topK);
    log.debug("Default profile: final result {} document(s) (topK={})", result.size(), topK);
    return result;
  }

  /**
   * {@link RetrievalProfile#MCP} behavior: try a plain similarity search on the caller's own
   * query first (no LLM call); only fall back to rewrite/expansion when that search doesn't
   * look confident. Results are cached per store/query/params so a repeated tool call inside
   * the same agent loop costs nothing.
   */
  private List<Document> retrieveMcpProfile(
      String storeId, DocumentRetriever retriever, Query original, int topK,
      double similarityThreshold, ValidatedFilter filter) {
    boolean cacheEnabled = properties.getCache().isEnabled();
    String cacheKey = cacheEnabled
        ? cacheKey(storeId, original.text(), topK, similarityThreshold, filter)
        : null;

    if (cacheEnabled) {
      Optional<List<Document>> cached = mcpResultCache.get(cacheKey);
      if (cached.isPresent()) {
        log.debug("MCP profile: cache hit for store='{}' key='{}' ({} document(s))",
            storeId, cacheKey, cached.get().size());
        recordCache(true);
        return cached.get();
      }
      log.debug("MCP profile: cache miss for store='{}' key='{}'", storeId, cacheKey);
      recordCache(false);
    }

    List<Document> result = computeMcpResult(properties.getProfiles().getMcp(), retriever, original, topK);

    if (cacheEnabled) {
      mcpResultCache.put(cacheKey, result);
      log.debug("MCP profile: cached {} document(s) under key='{}'", result.size(), cacheKey);
    }
    return result;
  }

  private List<Document> computeMcpResult(
      AgenticRetrievalProperties.Profiles.Mcp mcpProps, DocumentRetriever retriever, Query original, int topK) {
    List<Document> baseline = retriever.retrieve(original);
    log.debug("MCP profile: baseline similarity search returned {} document(s) for '{}'",
        baseline.size(), original.text());
    recordStage("retrieve", false);

    boolean confident = mcpProps.getAdaptive().isEnabled() && isConfident(baseline, mcpProps.getAdaptive());
    boolean canRewrite = !confident && mcpProps.isUseRewrite() && rewriteQueryTransformer.isPresent();
    log.debug("MCP profile: adaptive gate confident={} (enabled={}) -> {}",
        confident, mcpProps.getAdaptive().isEnabled(),
        canRewrite ? "escalating to rewrite/expansion" : "using baseline as-is");

    List<Document> joined;
    if (!canRewrite) {
      recordStage("rewrite", true);
      recordStage("expand", true);
      joined = baseline;
    } else {
      List<Query> alternates = buildAlternateQueries(mcpProps, original);
      log.debug("MCP profile: rewrite/expansion produced {} alternate quer{}",
          alternates.size(), alternates.size() == 1 ? "y" : "ies");
      recordStage("rewrite", false);
      recordStage("expand", alternates.size() <= 1);
      joined = joinWithBaseline(retriever, original, baseline, alternates);
      log.debug("MCP profile: joined baseline + alternates into {} document(s)", joined.size());
    }

    List<Document> deduped = properties.getDedup().isEnabled()
        ? dedupPostProcessor.process(original, joined)
        : joined;
    if (properties.getDedup().isEnabled()) {
      log.debug("MCP profile: dedup {} -> {} document(s)", joined.size(), deduped.size());
    }

    boolean rerankRan = mcpProps.isUseRerank() && rerankPostProcessor.isPresent();
    recordStage("rerank", !rerankRan);
    List<Document> reranked = rerankRan ? rerankPostProcessor.get().process(original, deduped) : deduped;
    if (rerankRan) {
      log.debug("MCP profile: rerank {} -> {} document(s)", deduped.size(), reranked.size());
    }

    List<Document> result = limitToTopK(reranked, topK);
    log.debug("MCP retrieval: confident={} rewriteRan={} rerankRan={} baseline={} final={}",
        confident, canRewrite, rerankRan, baseline.size(), result.size());
    return result;
  }

  /** True when the plain similarity search on the original query already looks good enough. */
  private boolean isConfident(List<Document> baseline, AgenticRetrievalProperties.Profiles.Mcp.Adaptive adaptive) {
    double topScore = baseline.stream()
        .map(Document::getScore)
        .filter(Objects::nonNull)
        .max(Double::compareTo)
        .orElse(0.0);
    return baseline.size() >= adaptive.getMinHits() && topScore >= adaptive.getConfidentScore();
  }

  /** Rewrite (+ multi-query expansion, if configured), folded into one LLM call when both apply. */
  private List<Query> buildAlternateQueries(AgenticRetrievalProperties.Profiles.Mcp mcpProps, Query original) {
    if (mcpProps.isUseMultiQuery() && mergedExpander.isPresent()) {
      return mergedExpander.get().expand(original);
    }
    Query transformed = rewriteQueryTransformer.get().transform(original);
    if (mcpProps.isUseMultiQuery() && multiQueryExpander.isPresent()) {
      return multiQueryExpander.get().expand(transformed);
    }
    return List.of(transformed);
  }

  /** Retrieves each alternate query (in parallel when there's more than one) and joins them with the baseline. */
  private List<Document> joinWithBaseline(
      DocumentRetriever retriever, Query original, List<Document> baseline, List<Query> alternates) {
    Map<Query, List<Document>> alternateResults = alternates.size() == 1
        ? Map.of(alternates.get(0), retriever.retrieve(alternates.get(0)))
        : retrieveConcurrently(retriever, alternates);

    Map<Query, List<List<Document>>> perQuery = new LinkedHashMap<>();
    perQuery.put(original, List.of(baseline));
    alternateResults.forEach((query, docs) -> perQuery.merge(query, List.of(docs), (existing, added) -> {
      List<List<Document>> merged = new ArrayList<>(existing);
      merged.addAll(added);
      return merged;
    }));
    return documentJoiner.join(perQuery);
  }

  /** One virtual thread per query: this is blocking I/O (embedding call + vector-store search). */
  private Map<Query, List<Document>> retrieveConcurrently(DocumentRetriever retriever, List<Query> queries) {
    log.debug("Dispatching {} alternate quer{} concurrently (1 virtual thread each)",
        queries.size(), queries.size() == 1 ? "y" : "ies");
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Map<Query, Future<List<Document>>> futures = new LinkedHashMap<>();
      for (Query query : queries) {
        futures.put(query, executor.submit(() -> retriever.retrieve(query)));
      }
      Map<Query, List<Document>> results = new LinkedHashMap<>();
      futures.forEach((query, future) -> {
        List<Document> retrieved = awaitRetrieval(future);
        log.debug("Concurrent retrieval: {} document(s) for query '{}'", retrieved.size(), query.text());
        results.put(query, retrieved);
      });
      return results;
    }
  }

  private List<Document> awaitRetrieval(Future<List<Document>> future) {
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for a retrieval task", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("Retrieval task failed unexpectedly", e.getCause());
    }
  }

  private List<Document> limitToTopK(List<Document> documents, int topK) {
    return documents.size() <= topK ? documents : documents.stream().limit(topK).toList();
  }

  private String cacheKey(
      String storeId, String queryText, int topK, double similarityThreshold, ValidatedFilter filter) {
    String normalizedQuery = queryText.strip().toLowerCase(Locale.ROOT);
    return storeId + "::" + normalizedQuery + "::" + topK + "::" + similarityThreshold + "::"
        + (filter == null ? "" : filter.canonical());
  }

  private void recordStage(String stage, boolean skipped) {
    meterRegistry.counter("rag.agentic.stage", "stage", stage, "skipped", String.valueOf(skipped)).increment();
  }

  private void recordCache(boolean hit) {
    meterRegistry.counter("rag.agentic.cache", "result", hit ? "hit" : "miss").increment();
  }

  /** Used by {@code ChatService} to build a per-request RAG advisor for the chat flow. */
  public RetrievalAugmentationAdvisor buildAdvisor(
      String storeId, int topK, double similarityThreshold, ValidatedFilter filter) {
    log.debug("Building chat RAG advisor: storeId={} topK={} similarityThreshold={} filter={}",
        storeId, topK, similarityThreshold, filter == null ? null : filter.canonical());
    VectorStore store = vectorStoreRegistry.getStore(storeId);
    DocumentRetriever retriever = buildRetriever(store, topK, similarityThreshold, filter);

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
      VectorStore store, int topK, double similarityThreshold, ValidatedFilter filter) {
    VectorStoreDocumentRetriever.Builder builder = VectorStoreDocumentRetriever.builder()
        .vectorStore(store)
        .topK(topK)
        .similarityThreshold(similarityThreshold);
    if (filter != null && filter.expression() != null) {
      builder.filterExpression(filter.expression());
    }
    return builder.build();
  }
}
