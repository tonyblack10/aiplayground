package io.tonyblack10.aiplayground.rag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import redis.clients.jedis.RedisClient;

class RedisMcpResultCacheTest {

  private final RedisClient redisClient = mock(RedisClient.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final AgenticRetrievalProperties properties = new AgenticRetrievalProperties();
  private final RedisMcpResultCache cache = new RedisMcpResultCache(redisClient, objectMapper, properties);

  @Test
  void putSerializesDocumentsAndWritesWithConfiguredTtl() {
    properties.getCache().setTtlSeconds(123);
    Document doc = Document.builder().id("d1").text("content").metadata("source", "readme.md").score(0.8).build();

    cache.put("simpleVectorStore::query", List.of(doc));

    verify(redisClient).setex(eq("rag:agentic:mcp:simpleVectorStore::query"), eq(123L), anyString());
  }

  @Test
  void getDeserializesWhatWasPut() {
    Document doc = Document.builder().id("d1").text("content").metadata("source", "readme.md").score(0.8).build();
    String[] captured = new String[1];
    org.mockito.Mockito.doAnswer(inv -> {
      captured[0] = inv.getArgument(2);
      return "OK";
    }).when(redisClient).setex(anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString());

    cache.put("simpleVectorStore::query", List.of(doc));
    when(redisClient.get("rag:agentic:mcp:simpleVectorStore::query")).thenReturn(captured[0]);

    Optional<List<Document>> result = cache.get("simpleVectorStore::query");

    assertThat(result).isPresent();
    assertThat(result.get()).hasSize(1);
    Document restored = result.get().get(0);
    assertThat(restored.getId()).isEqualTo("d1");
    assertThat(restored.getText()).isEqualTo("content");
    assertThat(restored.getScore()).isEqualTo(0.8);
    assertThat(restored.getMetadata()).containsEntry("source", "readme.md");
  }

  @Test
  void getReturnsEmptyWhenKeyIsMissing() {
    when(redisClient.get(anyString())).thenReturn(null);

    Optional<List<Document>> result = cache.get("simpleVectorStore::query");

    assertThat(result).isEmpty();
  }

  @Test
  void getFailsOpenWhenRedisThrows() {
    when(redisClient.get(anyString())).thenThrow(new RuntimeException("connection refused"));

    Optional<List<Document>> result = cache.get("simpleVectorStore::query");

    assertThat(result).isEmpty();
  }

  @Test
  void putFailsOpenWhenRedisThrows() {
    org.mockito.Mockito.doThrow(new RuntimeException("connection refused"))
        .when(redisClient).setex(anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString());

    org.assertj.core.api.Assertions.assertThatCode(() ->
        cache.put("simpleVectorStore::query", List.of(Document.builder().id("d1").text("content").build())))
        .doesNotThrowAnyException();
  }

  @Test
  void invalidateStoreDeletesOnlyKeysUnderThatStorePrefix() {
    when(redisClient.keys("rag:agentic:mcp:simpleVectorStore::*"))
        .thenReturn(Set.of("rag:agentic:mcp:simpleVectorStore::query one", "rag:agentic:mcp:simpleVectorStore::query two"));

    cache.invalidateStore("simpleVectorStore");

    verify(redisClient).del(org.mockito.ArgumentMatchers.any(String[].class));
  }

  @Test
  void invalidateStoreSkipsDeleteWhenNoKeysMatch() {
    when(redisClient.keys(anyString())).thenReturn(Set.of());

    cache.invalidateStore("simpleVectorStore");

    verify(redisClient, never()).del(org.mockito.ArgumentMatchers.any(String[].class));
  }

  @Test
  void invalidateStoreFailsOpenWhenRedisThrows() {
    when(redisClient.keys(anyString())).thenThrow(new RuntimeException("connection refused"));

    org.assertj.core.api.Assertions.assertThatCode(() -> cache.invalidateStore("simpleVectorStore"))
        .doesNotThrowAnyException();
  }
}
