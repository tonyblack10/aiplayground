package io.tonyblack10.aiplayground.util.ingestor;

import io.tonyblack10.aiplayground.config.rag.vectorstore.RedisVectorStoreProperties;
import io.tonyblack10.aiplayground.rag.model.VectorStoreInfo;
import io.tonyblack10.aiplayground.rag.registry.DocumentRegistry;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.markdown.MarkdownDocumentReader;
import org.springframework.ai.reader.markdown.config.MarkdownDocumentReaderConfig;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Batch-ingests every {@code .md}/{@code .markdown} file found (recursively, including
 * subfolders) under {@code app.rag.markdown-ingest.source-folder} into the vector store
 * identified by {@code app.rag.markdown-ingest.store-id}, parsing each file with Spring AI's
 * {@link MarkdownDocumentReader}.
 *
 * <p>Disabled by default so it never runs as a side effect of a normal {@code mvn
 * spring-boot:run}. Enable it with {@code app.rag.markdown-ingest.enabled=true} and point
 * {@code app.rag.markdown-ingest.source-folder} at the folder to import; optionally override
 * {@code app.rag.markdown-ingest.store-id} (defaults to {@code simpleVectorStore}).
 *
 * <pre>
 *   app.rag.markdown-ingest.enabled=true
 *   app.rag.markdown-ingest.source-folder=/path/to/docs
 *   app.rag.markdown-ingest.store-id=pgVectorStore
 * </pre>
 *
 * <p>Each file is read, parsed and chunked on its own virtual thread: this workload is
 * dominated by blocking I/O (disk reads, plus the embedding-model network call triggered
 * inside {@link VectorStore#add}) rather than CPU work, which is exactly what virtual
 * threads are built for — a large folder no longer has to be ingested one file at a time.
 * The {@code VectorStore.add} call itself is synchronized on the store instance, since not
 * every backend wired into this app documents itself as safe for concurrent writers; parsing
 * and token counting still run fully in parallel ahead of that point.
 *
 * <p>At the end of the run, writes a Markdown execution report under {@code docs/} with
 * elapsed time, files/chunks/tokens processed and a description of the metadata schema
 * (with real examples and example searches) for the target vector store.
 */
//@Component
public class MarkdownFolderIngestRunner implements CommandLineRunner {

  private static final Logger log = LoggerFactory.getLogger(MarkdownFolderIngestRunner.class);

  private static final Set<String> MARKDOWN_EXTENSIONS = Set.of(".md", ".markdown");
  private static final TokenTextSplitter SPLITTER = TokenTextSplitter.builder().build();
  private static final DateTimeFormatter FILE_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
  private static final DateTimeFormatter DISPLAY_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

  private final VectorStoreRegistry vectorStoreRegistry;
  private final DocumentRegistry documentRegistry;
  private final RedisVectorStoreProperties redisVectorStoreProperties;
  private final TokenCountEstimator tokenCountEstimator = new JTokkitTokenCountEstimator();
  private final boolean enabled;
  private final String sourceFolder;
  private final String storeId;
  private final Path reportsFolder = Path.of("docs");

  public MarkdownFolderIngestRunner(
      VectorStoreRegistry vectorStoreRegistry,
      DocumentRegistry documentRegistry,
      RedisVectorStoreProperties redisVectorStoreProperties,
      @Value("${app.rag.markdown-ingest.enabled:false}") boolean enabled,
      @Value("${app.rag.markdown-ingest.source-folder:}") String sourceFolder,
      @Value("${app.rag.markdown-ingest.store-id:simpleVectorStore}") String storeId) {
    this.vectorStoreRegistry = vectorStoreRegistry;
    this.documentRegistry = documentRegistry;
    this.redisVectorStoreProperties = redisVectorStoreProperties;
    this.enabled = enabled;
    this.sourceFolder = sourceFolder;
    this.storeId = storeId;
  }

  @Override
  public void run(String... args) {
    if (!enabled) {
      return;
    }
    if (!StringUtils.hasText(sourceFolder)) {
      log.warn("app.rag.markdown-ingest.enabled=true but app.rag.markdown-ingest.source-folder is not set; "
          + "skipping ingest");
      return;
    }
    Path root = Path.of(sourceFolder);
    if (!Files.isDirectory(root)) {
      log.warn("app.rag.markdown-ingest.source-folder '{}' is not a directory; skipping ingest", sourceFolder);
      return;
    }

    VectorStoreInfo storeInfo;
    VectorStore vectorStore;
    try {
      storeInfo = vectorStoreRegistry.getStoreInfo(storeId);
      vectorStore = vectorStoreRegistry.getStore(storeId);
    } catch (Exception e) {
      log.warn("Unknown vector store '{}' in app.rag.markdown-ingest.store-id; skipping ingest", storeId);
      return;
    }

    List<Path> files = discoverMarkdownFiles(root);
    log.info("Starting Markdown ingest from '{}' into store '{}' ({} file(s) found, 1 virtual thread per file)",
        root, storeId, files.size());

    Instant start = Instant.now();
    List<FileIngestResult> results = ingestConcurrently(files, root, vectorStore);
    Duration elapsed = Duration.between(start, Instant.now());
    IngestSummary summary = summarize(results);

    log.info("Markdown ingest finished: {} file(s) processed, {} failed, {} chunk(s), ~{} token(s), elapsed {}",
        summary.processed(), summary.failed(), summary.totalChunks(), summary.totalTokens(), elapsed);
    System.out.printf(
        "Markdown ingest finished: %d file(s) processed, %d failed, %d chunk(s), ~%d token(s), elapsed %s%n",
        summary.processed(), summary.failed(), summary.totalChunks(), summary.totalTokens(),
        formatDuration(elapsed));

    try {
      Path reportPath = writeReport(root, storeInfo, results, summary, start, elapsed);
      log.info("Ingest report written to '{}'", reportPath.toAbsolutePath());
    } catch (IOException e) {
      log.error("Failed to write ingest report", e);
    }
  }

  private List<Path> discoverMarkdownFiles(Path root) {
    try (Stream<Path> paths = Files.walk(root)) {
      return paths
          .filter(Files::isRegularFile)
          .filter(p -> hasMarkdownExtension(p.getFileName().toString()))
          .sorted()
          .toList();
    } catch (IOException e) {
      log.error("Failed to walk folder '{}'", root, e);
      return List.of();
    }
  }

  private boolean hasMarkdownExtension(String filename) {
    String lower = filename.toLowerCase(Locale.ROOT);
    return MARKDOWN_EXTENSIONS.stream().anyMatch(lower::endsWith);
  }

  private List<FileIngestResult> ingestConcurrently(List<Path> files, Path root, VectorStore vectorStore) {
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<FileIngestResult>> futures = files.stream()
          .map(file -> executor.submit(() -> ingestFile(file, root, vectorStore)))
          .toList();

      List<FileIngestResult> results = new ArrayList<>(futures.size());
      for (Future<FileIngestResult> future : futures) {
        results.add(awaitResult(future));
      }
      return results;
    }
  }

  private FileIngestResult awaitResult(Future<FileIngestResult> future) {
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for a Markdown ingest task", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException("Markdown ingest task failed unexpectedly", e.getCause());
    }
  }

  private FileIngestResult ingestFile(Path file, Path root, VectorStore vectorStore) {
    String relativePath = root.relativize(file).toString().replace('\\', '/');
    try {
      Resource resource = new FileSystemResource(file);
      MarkdownDocumentReaderConfig config = MarkdownDocumentReaderConfig.builder()
          .withIncludeCodeBlock(true)
          .withIncludeBlockquote(true)
          .withHorizontalRuleCreateDocument(false)
          .withAdditionalMetadata("source", relativePath)
          .build();

      List<Document> sections = new MarkdownDocumentReader(resource, config).get();
      List<Document> chunks = SPLITTER.apply(sections);
      int tokens = chunks.stream().mapToInt(d -> tokenCountEstimator.estimate(d.getText())).sum();

      // Not every VectorStore backend wired into this app documents itself as safe for
      // concurrent writers, so the actual write (and the embedding call it triggers) is
      // serialized here while parsing/splitting above runs fully in parallel across files.
      synchronized (vectorStore) {
        vectorStore.add(chunks);
      }
      documentRegistry.register(storeId, chunks);

      Map<String, Object> sampleMetadata = chunks.isEmpty() ? Map.of() : chunks.get(0).getMetadata();
      return FileIngestResult.success(relativePath, chunks.size(), tokens, sampleMetadata);
    } catch (Exception e) {
      log.warn("Failed to ingest '{}': {}", relativePath, e.getMessage());
      return FileIngestResult.failure(relativePath, e.getMessage());
    }
  }

  private IngestSummary summarize(List<FileIngestResult> results) {
    int processed = 0;
    int failed = 0;
    int totalChunks = 0;
    int totalTokens = 0;
    for (FileIngestResult r : results) {
      if (r.success()) {
        processed++;
        totalChunks += r.chunkCount();
        totalTokens += r.tokenCount();
      } else {
        failed++;
      }
    }
    return new IngestSummary(results.size(), processed, failed, totalChunks, totalTokens);
  }

  // ── Report generation ───────────────────────────────────────────────────

  private Path writeReport(Path root, VectorStoreInfo storeInfo, List<FileIngestResult> results,
      IngestSummary summary, Instant start, Duration elapsed) throws IOException {
    Files.createDirectories(reportsFolder);
    String fileName = "rag-ingest-report-" + FILE_TIMESTAMP.format(start) + ".md";
    Path reportPath = reportsFolder.resolve(fileName);
    String content = buildReportMarkdown(root, storeInfo, results, summary, start, elapsed);
    Files.writeString(reportPath, content, StandardCharsets.UTF_8);
    return reportPath;
  }

  private String buildReportMarkdown(Path root, VectorStoreInfo storeInfo, List<FileIngestResult> results,
      IngestSummary summary, Instant start, Duration elapsed) {
    Map<String, Object> sampleMetadata = firstSampleMetadata(results);

    StringBuilder sb = new StringBuilder();
    sb.append("# Relatório de Ingestão — RAG (Markdown)\n\n");
    sb.append("Relatório gerado automaticamente por `MarkdownFolderIngestRunner` ")
        .append("(`io.tonyblack10.aiplayground.util.ingestor`).\n\n");

    sb.append("## Resumo da execução\n\n");
    sb.append("| Campo | Valor |\n|---|---|\n");
    sb.append("| Diretório de origem | `").append(root.toAbsolutePath()).append("` |\n");
    sb.append("| Vector store | `").append(storeInfo.id()).append("` — ").append(storeInfo.displayName())
        .append(" (tipo `").append(storeInfo.type()).append("`) |\n");
    sb.append("| Iniciado em | ").append(DISPLAY_TIMESTAMP.format(start)).append(" |\n");
    sb.append("| Tempo total de execução | ").append(formatDuration(elapsed)).append(" |\n");
    sb.append("| Extensões consideradas | `.md`, `.markdown` |\n");
    sb.append("| Modelo de paralelismo | 1 virtual thread por arquivo ")
        .append("(`Executors.newVirtualThreadPerTaskExecutor`) |\n");
    sb.append("| Arquivos encontrados | ").append(summary.totalFiles()).append(" |\n");
    sb.append("| Arquivos processados com sucesso | ").append(summary.processed()).append(" |\n");
    sb.append("| Arquivos com falha | ").append(summary.failed()).append(" |\n");
    sb.append("| Chunks gerados (documentos indexados) | ").append(summary.totalChunks()).append(" |\n");
    sb.append("| Tokens estimados (embedding) | ~").append(summary.totalTokens()).append(" |\n\n");

    sb.append("> **Sobre a contagem de tokens:** é uma *estimativa* calculada localmente com o ")
        .append("`JTokkitTokenCountEstimator` do Spring AI (mesmo encoding usado pelos modelos GPT / ")
        .append("`text-embedding-3-*`), aplicada ao texto de cada chunk gerado. Não é o valor de uso ")
        .append("faturado pela OpenAI — que só é retornado pela própria API no momento da chamada — ")
        .append("mas é uma aproximação confiável para dimensionar o volume/custo da ingestão.\n\n");

    sb.append("## Arquivos processados\n\n");
    sb.append("| Arquivo | Status | Chunks | Tokens (estimados) | Observação |\n|---|---|---|---|---|\n");
    for (FileIngestResult r : results) {
      sb.append("| `").append(r.relativePath()).append("` | ")
          .append(r.success() ? "✅ sucesso" : "❌ falha").append(" | ")
          .append(r.success() ? r.chunkCount() : "-").append(" | ")
          .append(r.success() ? r.tokenCount() : "-").append(" | ")
          .append(r.success() ? "" : escapeMarkdown(r.errorMessage())).append(" |\n");
    }
    sb.append("\n");

    sb.append(metadataSchemaSection(storeInfo, sampleMetadata));
    return sb.toString();
  }

  private Map<String, Object> firstSampleMetadata(List<FileIngestResult> results) {
    return results.stream()
        .filter(FileIngestResult::success)
        .map(FileIngestResult::sampleMetadata)
        .filter(m -> !m.isEmpty())
        .findFirst()
        .orElse(Map.of());
  }

  /**
   * Describes the metadata schema/typing and gives an example search for the vector store
   * type actually used in this run — each backend handles metadata differently, so this is
   * generated per {@link VectorStoreInfo#type()} rather than being a single generic section.
   */
  private String metadataSchemaSection(VectorStoreInfo storeInfo, Map<String, Object> sampleMetadata) {
    StringBuilder sb = new StringBuilder();
    sb.append("## Metadados no vector store `").append(storeInfo.type()).append("`\n\n");

    switch (storeInfo.type()) {
      case "SIMPLE" -> {
        sb.append("O **Simple Vector Store** é um índice em memória (persistido em `vectorstore.json`), ")
            .append("sem schema fixo: cada valor de metadado é gravado com o mesmo tipo Java/Jackson com ")
            .append("que chegou (`String`, `Integer`/`Long`, `Double`, `Boolean`, `List`, `Map`), sem ")
            .append("nenhuma conversão de tipo.\n\n");
        appendObservedMetadataTable(sb, sampleMetadata);
        sb.append("\n**Exemplo de busca com filtro** (sintaxe do `FilterExpressionBuilder` do Spring AI):\n\n")
            .append("```\n").append(exampleFilter(sampleMetadata)).append("\n```\n\n");
      }
      case "PGVECTOR" -> {
        sb.append("O **PgVector Store** grava os metadados em uma coluna `JSONB` (tabela `vector_store`, ")
            .append("schema `public`), também sem schema fixo em tempo de escrita — qualquer chave/valor ")
            .append("serializável em JSON é aceito. Os tipos JSON nativos (string, number, boolean, object, ")
            .append("array) são preservados; para filtrar por comparação numérica é o próprio valor gravado ")
            .append("que precisa já ser um número JSON, senão o Postgres compara como texto.\n\n");
        appendObservedMetadataTable(sb, sampleMetadata);
        sb.append("\n**Exemplo de busca com filtro:**\n\n")
            .append("```\n").append(exampleFilter(sampleMetadata)).append("\n```\n\n")
            .append("Internamente o Spring AI traduz essa expressão em uma condição sobre a coluna JSONB, ")
            .append("por exemplo `metadata ->> 'source' = 'guia.md'`.\n\n");
      }
      case "REDIS" -> {
        sb.append("O **Redis Vector Store** usa RediSearch e exige schema declarado: todo metadado que ")
            .append("precisa ser filtrável em busca tem que ser registrado antecipadamente em ")
            .append("`app.rag.redis.stores[].metadata-fields`, com um dos três tipos suportados:\n\n");
        sb.append("| Tipo RediSearch | Uso típico | Suporta filtro por |\n|---|---|---|\n")
            .append("| `TAG` | valores categóricos/exatos (ex.: nome de arquivo, categoria) | ")
            .append("igualdade / lista de valores |\n")
            .append("| `NUMERIC` | números (ex.: página, versão, timestamp) | ")
            .append("igualdade e faixas (`>`, `<`, `>=`, `<=`) |\n")
            .append("| `TEXT` | texto livre | busca textual (full-text) |\n\n")
            .append("Metadados não declarados em `metadata-fields` continuam sendo gravados no documento, ")
            .append("mas **não podem ser usados em filtros de busca** até serem declarados.\n\n");
        sb.append(redisConfiguredFieldsTable(storeInfo.id()));
        sb.append("\n");
        appendObservedMetadataTable(sb, sampleMetadata);
        sb.append("\n**Exemplo de busca com filtro** (supondo um campo `TAG` chamado `source` declarado):\n\n")
            .append("```\n").append(exampleFilter(sampleMetadata)).append("\n```\n\n");
      }
      default -> sb.append("Tipo de vector store não reconhecido para gerar a documentação de metadados.\n\n");
    }
    return sb.toString();
  }

  private String redisConfiguredFieldsTable(String storeId) {
    Optional<RedisVectorStoreProperties.StoreConfig> config = redisVectorStoreProperties.getStores().stream()
        .filter(c -> storeId.equals(c.getName()))
        .findFirst();
    if (config.isEmpty() || config.get().getMetadataFields().isEmpty()) {
      return "**Campos de metadado declarados nesta store** (`app.rag.redis.stores[].metadata-fields`): "
          + "nenhum — atualmente **nenhum metadado é filtrável em busca** nesta store até que campos "
          + "sejam declarados na configuração.\n";
    }
    StringBuilder sb = new StringBuilder("**Campos de metadado declarados nesta store:**\n\n");
    sb.append("| Campo | Tipo declarado |\n|---|---|\n");
    for (RedisVectorStoreProperties.MetadataFieldConfig field : config.get().getMetadataFields()) {
      sb.append("| `").append(field.getName()).append("` | `").append(field.getType()).append("` |\n");
    }
    return sb.toString();
  }

  private void appendObservedMetadataTable(StringBuilder sb, Map<String, Object> sampleMetadata) {
    sb.append("**Exemplo real de metadados observado nesta execução:**\n\n");
    if (sampleMetadata.isEmpty()) {
      sb.append("_Nenhum arquivo processado com sucesso nesta execução para extrair um exemplo real._\n");
      return;
    }
    sb.append("| Chave | Tipo observado (Java) | Exemplo de valor |\n|---|---|---|\n");
    sampleMetadata.forEach((key, value) -> sb.append("| `").append(key).append("` | `")
        .append(value == null ? "null" : value.getClass().getSimpleName()).append("` | ")
        .append(formatSampleValue(value)).append(" |\n"));
  }

  private String exampleFilter(Map<String, Object> sampleMetadata) {
    Object source = sampleMetadata.get("source");
    return source != null ? "source == '" + source + "'" : "campo == 'valor'";
  }

  private String formatSampleValue(Object value) {
    if (value == null) {
      return "`null`";
    }
    String text = value.toString();
    if (text.length() > 80) {
      text = text.substring(0, 77) + "...";
    }
    return "`" + escapeMarkdown(text) + "`";
  }

  private String escapeMarkdown(String text) {
    if (text == null) {
      return "";
    }
    return text.replace("|", "\\|").replace("\n", " ").trim();
  }

  private String formatDuration(Duration d) {
    return String.format("%d.%03ds", d.toSeconds(), d.toMillisPart());
  }

  // ── Internal result types ───────────────────────────────────────────────

  private record FileIngestResult(
      String relativePath, boolean success, int chunkCount, int tokenCount,
      Map<String, Object> sampleMetadata, String errorMessage) {

    static FileIngestResult success(String relativePath, int chunkCount, int tokenCount,
        Map<String, Object> sampleMetadata) {
      return new FileIngestResult(relativePath, true, chunkCount, tokenCount, sampleMetadata, null);
    }

    static FileIngestResult failure(String relativePath, String errorMessage) {
      return new FileIngestResult(relativePath, false, 0, 0, Map.of(), errorMessage);
    }
  }

  private record IngestSummary(int totalFiles, int processed, int failed, int totalChunks, int totalTokens) {}
}
