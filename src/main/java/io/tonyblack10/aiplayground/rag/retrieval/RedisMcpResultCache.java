package io.tonyblack10.aiplayground.rag.retrieval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;
import redis.clients.jedis.RedisClient;

/**
 * Result cache for {@link RetrievalProfile#MCP} (used only by {@link AgenticRetrievalPipeline}),
 * backed by the app's own Redis connection — the same {@link RedisClient} bean used by
 * {@code RedisChatMemory} (see {@code RedisVectorStoreConfig}) — rather than an in-process cache.
 * That means a repeated {@code searchRagDocuments} query is a cache hit even across app restarts
 * and, once there's more than one instance, across instances.
 *
 * <p>Entries live under their own {@code rag:agentic:mcp:} key namespace, separate from chat
 * memory (`chat:memory:`) and the RediSearch vector-store indexes. Each entry is stored as a
 * JSON array (not the raw {@link Document}, whose Jackson contract targets the app's Jackson 3
 * classpath rather than the {@link ObjectMapper} bean injected here) with a TTL, so no explicit
 * cleanup is needed beyond {@link #invalidateStore}.
 *
 * <p>Fails open: any Redis or (de)serialization error is logged as a warning and treated as a
 * cache miss / no-op, so a Redis outage never blocks a search.
 */
@Component
public class RedisMcpResultCache {

  private static final Logger log = LoggerFactory.getLogger(RedisMcpResultCache.class);
  private static final String KEY_PREFIX = "rag:agentic:mcp:";

  private final RedisClient redisClient;
  private final ObjectMapper objectMapper;
  private final AgenticRetrievalProperties properties;

  public RedisMcpResultCache(
      RedisClient redisClient, ObjectMapper objectMapper, AgenticRetrievalProperties properties) {
    this.redisClient = redisClient;
    this.objectMapper = objectMapper;
    this.properties = properties;
  }

  /** {@code key} is the raw cache key built by {@link AgenticRetrievalPipeline} (starts with the store id). */
  public Optional<List<Document>> get(String key) {
    try {
      String json = redisClient.get(KEY_PREFIX + key);
      if (json == null) {
        return Optional.empty();
      }
      List<CachedDocument> cached = objectMapper.readValue(json, new TypeReference<List<CachedDocument>>() {});
      return Optional.of(cached.stream().map(CachedDocument::toDocument).toList());
    } catch (Exception e) {
      log.warn("Failed to read MCP result cache entry, treating as a miss", e);
      return Optional.empty();
    }
  }

  public void put(String key, List<Document> documents) {
    try {
      List<CachedDocument> cached = documents.stream().map(CachedDocument::from).toList();
      String json = objectMapper.writeValueAsString(cached);
      redisClient.setex(KEY_PREFIX + key, properties.getCache().getTtlSeconds(), json);
    } catch (Exception e) {
      log.warn("Failed to write MCP result cache entry", e);
    }
  }

  /** Drops every cached entry for {@code storeId} (raw keys are namespaced as {@code <storeId>::...}). */
  public void invalidateStore(String storeId) {
    try {
      Set<String> keys = redisClient.keys(KEY_PREFIX + storeId + "::*");
      if (!keys.isEmpty()) {
        redisClient.del(keys.toArray(new String[0]));
      }
    } catch (Exception e) {
      log.warn("Failed to invalidate MCP result cache for store '{}'", storeId, e);
    }
  }

  /** Serializable stand-in for {@link Document}, since its own Jackson contract targets Jackson 3. */
  private record CachedDocument(String id, String text, Map<String, Object> metadata, Double score) {

    static CachedDocument from(Document document) {
      return new CachedDocument(document.getId(), document.getText(), document.getMetadata(), document.getScore());
    }

    Document toDocument() {
      return Document.builder().id(id).text(text).metadata(metadata).score(score).build();
    }
  }
}
