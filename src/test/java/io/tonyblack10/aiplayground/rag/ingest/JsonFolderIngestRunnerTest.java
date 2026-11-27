package io.tonyblack10.aiplayground.rag.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

class JsonFolderIngestRunnerTest {

  @TempDir
  Path folder;

  @Test
  void splitsMarkdownIntoSectionsCarryingFileMetadata() throws Exception {
    Files.writeString(folder.resolve("doc.json"), """
        {"metadata": {"source": "kb", "year": 2024},
         "content": "# Intro\\n\\nHello.\\n\\n## Details\\n\\n> quote\\n\\nMore text."}
        """);
    Files.createDirectory(folder.resolve("sub"));
    Files.writeString(folder.resolve("sub/broken.json"), "{\"metadata\": {}}");

    ConcurrentLinkedQueue<Document> stored = new ConcurrentLinkedQueue<>();
    VectorStore store = mock(VectorStore.class);
    doAnswer(inv -> stored.addAll(inv.getArgument(0))).when(store).add(anyList());

    runner(store, 4).run();

    assertThat(stored).hasSize(2);
    assertThat(stored).extracting(d -> d.getMetadata().get("title")).containsExactlyInAnyOrder("Intro", "Details");
    assertThat(stored).allSatisfy(d -> {
      assertThat(d.getMetadata()).containsEntry("source", "kb").containsEntry("year", 2024);
      assertThat(d.getMetadata().get("sourceFile")).asString().endsWith("doc.json");
    });
  }

  @Test
  void writesBatchesConcurrentlyButNeverAboveTheLimit() throws Exception {
    for (int i = 0; i < 300; i++) {
      Files.writeString(folder.resolve("f" + i + ".json"),
          "{\"metadata\": {}, \"content\": \"# T" + i + "\\n\\nbody " + i + "\"}");
    }
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger maxInFlight = new AtomicInteger();
    AtomicInteger total = new AtomicInteger();
    VectorStore store = mock(VectorStore.class);
    doAnswer(inv -> {
      maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
      Thread.sleep(50); // simulate embedding + Redis latency
      total.addAndGet(((List<?>) inv.getArgument(0)).size());
      inFlight.decrementAndGet();
      return null;
    }).when(store).add(anyList());

    runner(store, 3).run();

    assertThat(total).hasValue(300);
    assertThat(maxInFlight.get()).isBetween(2, 3);
  }

  private JsonFolderIngestRunner runner(VectorStore store, int concurrency) {
    return new JsonFolderIngestRunner(Map.of("redisVectorStore", store), new ObjectMapper(), true,
        folder.toString(), "redisVectorStore", concurrency);
  }
}
