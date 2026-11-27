package io.tonyblack10.aiplayground.rag.ingest;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.markdown.MarkdownDocumentReader;
import org.springframework.ai.reader.markdown.config.MarkdownDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * Batch-ingests {@code .json} files found (recursively, including subfolders) under
 * {@code app.rag.ingest.source-folder} into a Redis vector store.
 *
 * <p>Disabled by default so it never runs as a side effect of a normal {@code mvn
 * spring-boot:run}. Enable it with {@code app.rag.ingest.enabled=true} and point
 * {@code app.rag.ingest.source-folder} at the folder to import; optionally override
 * {@code app.rag.ingest.store-name} (defaults to {@code redisVectorStore}, the store id
 * configured under {@code app.rag.redis.stores}) and {@code app.rag.ingest.concurrency}.
 *
 * <p>Each file must contain a {@code metadata} object and a markdown {@code content} string,
 * see {@link JsonDocumentPayload}. The content is parsed with {@link MarkdownDocumentReader}
 * (one document per heading section, adding {@code title}/{@code category} metadata), the
 * file's own metadata is attached to every section, and sections are then chunked with
 * {@link TokenTextSplitter} so none exceeds the embedding model's input limit.
 *
 * <p><b>Concurrency:</b> the cost of {@link VectorStore#add} is dominated by blocking network
 * I/O (the embedding-model HTTP call, then the Redis pipeline), so batches are written on
 * virtual threads, up to {@code concurrency} at a time. Parsing stays on the calling thread
 * (cheap local work) and blocks on the semaphore once that many writes are in flight, which
 * keeps memory bounded however large the folder is. Keep {@code concurrency} within the
 * embedding provider's rate limits and the Redis connection pool size (Jedis default: 8).
 * {@code RedisVectorStore} is safe to call concurrently: each write borrows its own pooled
 * connection. This runs once at startup, outside the reactive request pipeline, so plain
 * blocking I/O is fine here rather than scheduling on boundedElastic.
 */
//@Component
public class JsonFolderIngestRunner implements CommandLineRunner {

  private static final Logger log = LoggerFactory.getLogger(JsonFolderIngestRunner.class);
  /** Chunks per {@link VectorStore#add} call (the store's batching strategy may split it further). */
  private static final int BATCH_SIZE = 50;
  private static final TokenTextSplitter SPLITTER = TokenTextSplitter.builder().build();

  private final Map<String, VectorStore> redisVectorStores;
  private final ObjectMapper objectMapper;
  private final boolean enabled;
  private final String sourceFolder;
  private final String storeName;
  private final int concurrency;

  public JsonFolderIngestRunner(
      @Qualifier("redisVectorStores") Map<String, VectorStore> redisVectorStores,
      ObjectMapper objectMapper,
      @Value("${app.rag.ingest.enabled:false}") boolean enabled,
      @Value("${app.rag.ingest.source-folder:}") String sourceFolder,
      @Value("${app.rag.ingest.store-name:redisVectorStore}") String storeName,
      @Value("${app.rag.ingest.concurrency:4}") int concurrency) {
    Assert.isTrue(concurrency > 0, "app.rag.ingest.concurrency must be > 0");
    this.redisVectorStores = redisVectorStores;
    this.objectMapper = objectMapper;
    this.enabled = enabled;
    this.sourceFolder = sourceFolder;
    this.storeName = storeName;
    this.concurrency = concurrency;
  }

  @Override
  public void run(String... args) {
    if (!enabled) {
      return;
    }
    if (!StringUtils.hasText(sourceFolder)) {
      log.warn("app.rag.ingest.enabled=true but app.rag.ingest.source-folder is not set; skipping ingest");
      return;
    }
    VectorStore vectorStore = redisVectorStores.get(storeName);
    if (vectorStore == null) {
      log.warn("Unknown Redis vector store '{}'; configured stores: {}", storeName, redisVectorStores.keySet());
      return;
    }
    Path root = Path.of(sourceFolder);
    if (!Files.isDirectory(root)) {
      log.warn("app.rag.ingest.source-folder '{}' is not a directory; skipping ingest", sourceFolder);
      return;
    }

    log.info("Starting JSON ingest from '{}' into Redis store '{}' (concurrency={})", root, storeName, concurrency);
    Instant start = Instant.now();
    IngestStats stats = ingestFolder(root, vectorStore);
    Duration elapsed = Duration.between(start, Instant.now());

    System.out.printf(
        "JSON ingest finished: %d file(s) parsed, %d file(s) failed to parse, %d chunk(s) stored, "
            + "%d chunk(s) failed to store, elapsed %d.%03ds%n",
        stats.filesParsed.get(), stats.filesFailed.get(), stats.chunksStored.get(), stats.chunksFailed.get(),
        elapsed.toSeconds(), elapsed.toMillisPart());
    log.info("JSON ingest finished: {} file(s) parsed, {} failed to parse, {} chunk(s) stored, "
            + "{} chunk(s) failed to store, elapsed {}",
        stats.filesParsed.get(), stats.filesFailed.get(), stats.chunksStored.get(), stats.chunksFailed.get(),
        elapsed);
  }

  private IngestStats ingestFolder(Path root, VectorStore vectorStore) {
    IngestStats stats = new IngestStats();
    Semaphore inFlight = new Semaphore(concurrency);
    List<Document> batch = new ArrayList<>(BATCH_SIZE);

    // close() waits for every submitted write to finish before the stats are reported.
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Stream<Path> paths = Files.walk(root)) {
      List<Path> jsonFiles = paths
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".json"))
          .toList();

      for (Path file : jsonFiles) {
        List<Document> chunks;
        try {
          chunks = toChunks(file);
          stats.filesParsed.incrementAndGet();
        } catch (Exception e) {
          stats.filesFailed.incrementAndGet();
          log.warn("Failed to parse '{}': {}", file, e.getMessage());
          continue;
        }
        for (Document chunk : chunks) {
          batch.add(chunk);
          if (batch.size() >= BATCH_SIZE) {
            submitBatch(executor, inFlight, vectorStore, batch, stats);
            batch = new ArrayList<>(BATCH_SIZE);
          }
        }
      }
      if (!batch.isEmpty()) {
        submitBatch(executor, inFlight, vectorStore, batch, stats);
      }
    } catch (IOException e) {
      log.error("Failed to walk folder '{}'", root, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error("Interrupted while ingesting folder '{}'; some batches may not have been stored", root);
    }
    return stats;
  }

  /** Blocks until a write slot is free (backpressure), then writes the batch on a virtual thread. */
  private void submitBatch(ExecutorService executor, Semaphore inFlight, VectorStore vectorStore,
      List<Document> batch, IngestStats stats) throws InterruptedException {
    inFlight.acquire();
    executor.execute(() -> {
      try {
        vectorStore.add(batch);
        stats.chunksStored.addAndGet(batch.size());
      } catch (Exception e) {
        stats.chunksFailed.addAndGet(batch.size());
        log.warn("Failed to store a batch of {} chunk(s) from {}: {}",
            batch.size(), sourceFilesOf(batch), e.getMessage());
      } finally {
        inFlight.release();
      }
    });
  }

  private List<Document> toChunks(Path file) throws IOException {
    JsonDocumentPayload payload = objectMapper.readValue(file.toFile(), JsonDocumentPayload.class);
    if (!StringUtils.hasText(payload.content())) {
      throw new IOException("missing or blank 'content' field");
    }
    Map<String, Object> metadata = new LinkedHashMap<>(payload.metadataOrEmpty());
    metadata.putIfAbsent("sourceFile", file.toAbsolutePath().toString());

    // includeCodeBlock/includeBlockquote must be true: under the default config the reader's
    // visitor resets the current section (dropping its heading "title"/"category" metadata) as
    // soon as it hits a blockquote or fenced code block - see DocumentParserService#parseMd.
    MarkdownDocumentReaderConfig config = MarkdownDocumentReaderConfig.builder()
        .withIncludeCodeBlock(true)
        .withIncludeBlockquote(true)
        .withHorizontalRuleCreateDocument(false)
        .withAdditionalMetadata(metadata)
        .build();
    // Not the MarkdownDocumentReader(String, ...) constructor: that String is a resource
    // location (e.g. "classpath:..."), not the markdown text itself.
    ByteArrayResource markdown = new ByteArrayResource(payload.content().getBytes(StandardCharsets.UTF_8));
    List<Document> sections = new MarkdownDocumentReader(markdown, config).get();
    if (sections.isEmpty()) {
      throw new IOException("markdown 'content' produced no documents");
    }
    return SPLITTER.apply(sections);
  }

  private static List<Object> sourceFilesOf(List<Document> batch) {
    return batch.stream().map(d -> d.getMetadata().get("sourceFile")).filter(Objects::nonNull).distinct().toList();
  }

  /** Counters shared between the parsing thread and the virtual-thread writers. */
  private static final class IngestStats {
    final AtomicInteger filesParsed = new AtomicInteger();
    final AtomicInteger filesFailed = new AtomicInteger();
    final AtomicInteger chunksStored = new AtomicInteger();
    final AtomicInteger chunksFailed = new AtomicInteger();
  }
}
