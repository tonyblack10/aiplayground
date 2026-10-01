package io.tonyblack10.aiplayground.rag.filter;

import io.tonyblack10.aiplayground.config.rag.vectorstore.RedisVectorStoreProperties;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Maps a store-agnostic {@link SearchFilter} to the {@link VectorStoreFilter} of the target store. */
@Component
public class VectorStoreFilterFactory {

  private final VectorStoreRegistry vectorStoreRegistry;
  /** Redis store name -> (indexed metadata field -> type). */
  private final Map<String, Map<String, String>> redisIndexedFields = new LinkedHashMap<>();

  public VectorStoreFilterFactory(
      VectorStoreRegistry vectorStoreRegistry, RedisVectorStoreProperties redisVectorStoreProperties) {
    this.vectorStoreRegistry = vectorStoreRegistry;
    for (RedisVectorStoreProperties.StoreConfig store : redisVectorStoreProperties.getStores()) {
      Map<String, String> fields = new LinkedHashMap<>();
      store.getMetadataFields().forEach(f -> fields.put(f.getName(), f.getType()));
      redisIndexedFields.put(store.getName(), Map.copyOf(fields));
    }
  }

  public VectorStoreFilter create(String storeId, SearchFilter filter) {
    String type = vectorStoreRegistry.getStoreInfo(storeId).type();
    return switch (type) {
      case "SIMPLE" -> new SimpleStoreFilter(filter);
      case "PGVECTOR" -> new PgVectorStoreFilter(filter);
      case "REDIS" -> new RedisStoreFilter(filter, redisIndexedFields.getOrDefault(storeId, Map.of()));
      default -> throw new IllegalArgumentException("Metadata filtering is not supported for store type " + type);
    };
  }
}
