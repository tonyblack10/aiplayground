package io.tonyblack10.aiplayground.rag.mcp;

import io.tonyblack10.aiplayground.chat.service.tools.UserToolContext;
import io.tonyblack10.aiplayground.config.mcp.McpTransportHeaders;
import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import io.tonyblack10.aiplayground.rag.filter.FilterSchema;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter;
import io.tonyblack10.aiplayground.rag.filter.ValidatedFilter;
import io.tonyblack10.aiplayground.rag.filter.VectorStoreFilterFactory;
import io.tonyblack10.aiplayground.rag.model.DocumentEntry;
import io.tonyblack10.aiplayground.rag.retrieval.RetrievalProfile;
import io.tonyblack10.aiplayground.rag.service.DocumentManagementService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

@Service
public class RagSearchMcpTools {

  private static final Logger log = LoggerFactory.getLogger(RagSearchMcpTools.class);

  /** HTTP header carrying the target vector store name, without the {@link #VECTOR_STORE_SUFFIX}. */
  private static final String VECTOR_STORE_HEADER = "X-Vector-Store";

  /** Suffix appended to the header value to form the full vector store id (e.g. 'simple' -> 'simpleVectorStore'). */
  private static final String VECTOR_STORE_SUFFIX = "VectorStore";

  private final DocumentManagementService documentManagementService;
  private final AgenticRetrievalProperties agenticRetrievalProperties;
  private final VectorStoreFilterFactory vectorStoreFilterFactory;

  public RagSearchMcpTools(
      DocumentManagementService documentManagementService,
      AgenticRetrievalProperties agenticRetrievalProperties,
      VectorStoreFilterFactory vectorStoreFilterFactory) {
    this.documentManagementService = documentManagementService;
    this.agenticRetrievalProperties = agenticRetrievalProperties;
    this.vectorStoreFilterFactory = vectorStoreFilterFactory;
  }

  @Tool(description = "Search for RAG documents using semantic similarity in the vector store selected via the '"
      + VECTOR_STORE_HEADER + "' HTTP header. Write a specific, self-contained query (this search does not see "
      + "the conversation history) - results below the similarity threshold are already filtered out, and each "
      + "result's content/metadata may be trimmed to keep the response compact. Before passing 'filter', call the "
      + "'describeRagFilterSchema' tool to learn which metadata fields this store supports and what operators "
      + "apply to each.")
  public List<SearchResult> searchRagDocuments(
      @ToolParam(description = "Natural language query to find semantically similar documents") String query,
      @ToolParam(required = false, description = "Maximum number of results to return (1-20, default 5)") Integer topK,
      @ToolParam(required = false,
          description = "Minimum similarity score from 0.0 to 1.0 (default: app.rag.agentic.profiles.mcp.default-similarity-threshold)")
          Double similarityThreshold,
      @ToolParam(required = false, description = "Optional metadata filter, e.g. "
          + "{\"conditions\":[{\"key\":\"source\",\"op\":\"EQ\",\"value\":\"readme.md\"}]}. "
          + "Call 'describeRagFilterSchema' first for this store's exact fields/operators.") SearchFilter filter,
      ToolContext toolContext
  ) {
    var mcpProps = agenticRetrievalProperties.getProfiles().getMcp();
    int k = topK != null ? Math.clamp(topK, 1, 20) : 5;
    double threshold = similarityThreshold != null ? similarityThreshold : mcpProps.getDefaultSimilarityThreshold();
    String storeId = resolveStoreId(toolContext);
    ValidatedFilter validatedFilter = filter != null
        ? vectorStoreFilterFactory.create(storeId, filter).toValidatedFilter()
        : null;

    var userCtx = (UserToolContext) toolContext.getContext().get(UserToolContext.TOOL_CONTEXT_KEY);
    if (userCtx != null) {
      log.info("MCP tool invoked: searchRagDocuments | user='{}' authorities={} | store='{}' query='{}'",
          userCtx.username(), userCtx.authorities(), storeId, query);
    } else {
      log.info("MCP tool invoked: searchRagDocuments | store='{}' query='{}'", storeId, query);
    }

    List<Document> documents = documentManagementService
        .semanticSearch(RetrievalProfile.MCP, storeId, query, k, threshold, validatedFilter)
        .block();
    return trimToBudget(documents, mcpProps);
  }

  @Tool(description = "Describes the metadata filter schema of the vector store selected via the '"
      + VECTOR_STORE_HEADER + "' HTTP header: its filterable fields (or, for an open-schema store, the "
      + "commonly populated ones), each field's value type, and the operators it supports. Call this before "
      + "building a 'filter' for searchRagDocuments.")
  public FilterSchema describeRagFilterSchema(ToolContext toolContext) {
    String storeId = resolveStoreId(toolContext);
    log.info("MCP tool invoked: describeRagFilterSchema | store='{}'", storeId);
    return vectorStoreFilterFactory.describeSchema(storeId);
  }

  /**
   * Converts to {@link SearchResult}, keeping only the configured metadata keys and truncating
   * each result's content, then drops the lowest-scored trailing results until the whole
   * response fits {@code maxTotalChars} — the calling agent pays for this response in its own
   * context window.
   */
  private List<SearchResult> trimToBudget(List<Document> documents, AgenticRetrievalProperties.Profiles.Mcp mcpProps) {
    List<SearchResult> results = new ArrayList<>();
    int totalChars = 0;
    for (Document document : documents) {
      SearchResult result = SearchResult.from(document, mcpProps.getMaxContentChars(), mcpProps.getMetadataKeys());
      int resultChars = result.content() != null ? result.content().length() : 0;
      if (!results.isEmpty() && totalChars + resultChars > mcpProps.getMaxTotalChars()) {
        break;
      }
      results.add(result);
      totalChars += resultChars;
    }
    return results;
  }

  /** Combines the '{@value #VECTOR_STORE_HEADER}' header value with the '{@value #VECTOR_STORE_SUFFIX}' suffix. */
  private String resolveStoreId(ToolContext toolContext) {
    String storeName = McpTransportHeaders.from(toolContext).getFirst(VECTOR_STORE_HEADER);
    if (storeName == null || storeName.isBlank()) {
      throw new IllegalArgumentException(
          "Missing required '" + VECTOR_STORE_HEADER + "' header identifying the vector store (its name without the '"
              + VECTOR_STORE_SUFFIX + "' suffix)");
    }
    return storeName.strip() + VECTOR_STORE_SUFFIX;
  }

  public record SearchResult(String id, String content, Map<String, Object> metadata,
                             Double score) {

    static SearchResult from(Document doc, int maxContentChars, List<String> metadataKeys) {
      String content = doc.getText();
      if (content != null && content.length() > maxContentChars) {
        content = content.substring(0, maxContentChars);
      }
      Map<String, Object> metadata = new LinkedHashMap<>();
      for (String key : metadataKeys) {
        Object value = doc.getMetadata().get(key);
        if (value != null) {
          metadata.put(key, value);
        }
      }
      Double score = doc.getScore() != null ? Math.round(doc.getScore() * 100.0) / 100.0 : null;
      return new SearchResult(doc.getId(), content, metadata, score);
    }
  }

  public record DocumentSummary(String id, String source, String contentPreview,
                                String ingestedAt) {

    static DocumentSummary from(DocumentEntry entry) {
      return new DocumentSummary(
          entry.id(),
          entry.source(),
          entry.contentPreview(),
          entry.ingestedAt() != null ? entry.ingestedAt().toString() : null
      );
    }
  }

  public record StoreInfo(String id, String displayName, String type, boolean primary,
                          int documentCount) {

  }
}
