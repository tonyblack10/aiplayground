package io.tonyblack10.aiplayground.rag.filter;

import io.tonyblack10.aiplayground.config.rag.vectorstore.RedisVectorStoreProperties;
import io.tonyblack10.aiplayground.rag.filter.FilterSchema.FieldSchema;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Maps a store-agnostic {@link SearchFilter} to the {@link VectorStoreFilter} of the target store, and
 * describes each store's filter capabilities as a {@link FilterSchema} for the {@code describeRagFilterSchema}
 * MCP tool.
 */
@Component
public class VectorStoreFilterFactory {

  /**
   * Metadata keys this app's ingestion pipelines commonly populate on Simple/PgVector documents. Not
   * exhaustive — those stores accept any key, see {@link #openSchema}.
   */
  private static final List<FieldSchema> KNOWN_OPEN_SCHEMA_FIELDS = List.of(
      new FieldSchema("source", "STRING", List.copyOf(SearchFilter.STRING_OPERATORS),
          "Document origin (file name, URL, or import source id); set on nearly every document."),
      new FieldSchema("title", "STRING", List.copyOf(SearchFilter.STRING_OPERATORS),
          "Human-readable title; only set by some importers (e.g. Confluence)."));

  private final VectorStoreRegistry vectorStoreRegistry;
  /** Redis store name -> (indexed metadata field -> type). */
  private final Map<String, Map<String, String>> redisIndexedFields = new LinkedHashMap<>();

  public VectorStoreFilterFactory(
      VectorStoreRegistry vectorStoreRegistry, RedisVectorStoreProperties redisVectorStoreProperties) {
    this.vectorStoreRegistry = vectorStoreRegistry;
    for (RedisVectorStoreProperties.StoreConfig store : redisVectorStoreProperties.getStores()) {
      Map<String, String> fields = new LinkedHashMap<>();
      store.getMetadataFields().forEach(f -> fields.put(f.getName(), f.getType().name()));
      redisIndexedFields.put(store.getName(), Map.copyOf(fields));
    }
  }

  public VectorStoreFilter create(String storeId, SearchFilter filter) {
    String type = storeType(storeId);
    return switch (type) {
      case "SIMPLE" -> new SimpleStoreFilter(filter);
      case "PGVECTOR" -> new PgVectorStoreFilter(filter);
      case "REDIS" -> new RedisStoreFilter(filter, redisIndexedFields.getOrDefault(storeId, Map.of()));
      default -> throw new IllegalArgumentException("Metadata filtering is not supported for store type " + type);
    };
  }

  public FilterSchema describeSchema(String storeId) {
    String type = storeType(storeId);
    return switch (type) {
      case "SIMPLE", "PGVECTOR" -> openSchema(storeId, type);
      case "REDIS" -> redisSchema(storeId, type);
      default -> throw new IllegalArgumentException("Metadata filtering is not supported for store type " + type);
    };
  }

  private String storeType(String storeId) {
    return vectorStoreRegistry.getStoreInfo(storeId).type();
  }

  private FilterSchema openSchema(String storeId, String type) {
    String notes = "Any metadata key matching ^[A-Za-z_][A-Za-z0-9_]{0,63}$ is accepted, with every operator "
        + "supported (" + SearchFilter.ALL_OPERATORS + "); the fields below are simply the keys this app's "
        + "ingestion pipelines commonly populate, not an exhaustive list. Only use GT/GTE/LT/LTE against a "
        + "key whose values are actually numbers.";
    return new FilterSchema(storeId, type, true, notes, KNOWN_OPEN_SCHEMA_FIELDS);
  }

  private FilterSchema redisSchema(String storeId, String type) {
    Map<String, String> indexed = redisIndexedFields.getOrDefault(storeId, Map.of());
    List<FieldSchema> fields = indexed.entrySet().stream()
        .map(e -> new FieldSchema(
            e.getKey(),
            isNumeric(e.getValue()) ? "NUMBER" : "STRING",
            List.copyOf(RedisStoreFilter.operatorsFor(e.getValue())),
            describeRedisFieldType(e.getValue())))
        .toList();
    String notes = fields.isEmpty()
        ? "This Redis store has no indexed metadata fields configured (app.rag.redis.stores[].metadata-fields); "
            + "filtering is not available until one is added."
        : "Only the fields below can be filtered on; any other metadata key is rejected.";
    return new FilterSchema(storeId, type, false, notes, fields);
  }

  private static boolean isNumeric(String redisFieldType) {
    return "NUMERIC".equals(redisFieldType.toUpperCase(Locale.ROOT));
  }

  private static String describeRedisFieldType(String redisFieldType) {
    return switch (redisFieldType.toUpperCase(Locale.ROOT)) {
      case "NUMERIC" -> "Numeric metadata field; supports range comparisons.";
      case "TAG" -> "Exact-match metadata tag (case-sensitive); typically an id, category or enum value.";
      default -> "Full-text indexed metadata field.";
    };
  }
}
