package io.tonyblack10.aiplayground.rag.service;

import io.tonyblack10.aiplayground.rag.filter.ValidatedFilter;
import io.tonyblack10.aiplayground.rag.model.ConfluenceImportResult;
import io.tonyblack10.aiplayground.rag.model.DocumentEntry;
import io.tonyblack10.aiplayground.rag.model.DocumentImportRecord;
import io.tonyblack10.aiplayground.rag.model.FileUploadResult;
import io.tonyblack10.aiplayground.rag.model.MondayImportResult;
import io.tonyblack10.aiplayground.rag.model.S3ImportResult;
import io.tonyblack10.aiplayground.rag.model.UrlLinksImportResult;
import io.tonyblack10.aiplayground.rag.registry.DocumentRegistry;
import io.tonyblack10.aiplayground.rag.retrieval.AgenticRetrievalPipeline;
import io.tonyblack10.aiplayground.rag.retrieval.RetrievalProfile;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Service
public class DocumentManagementService {

  private final VectorStoreRegistry vectorStoreRegistry;
  private final DocumentRegistry documentRegistry;
  private final DocumentParserService parserService;
  private final GitHubImporter gitHubImportService;
  private final ConfluenceImportService confluenceImportService;
  private final MondayImportService mondayImportService;
  private final S3ImportService s3ImportService;
  private final UrlLinksImportService urlLinksImportService;
  private final ImportRecordS3Repository importRecordRepository;
  private final AgenticRetrievalPipeline agenticRetrievalPipeline;

  public DocumentManagementService(
      VectorStoreRegistry vectorStoreRegistry,
      DocumentRegistry documentRegistry,
      DocumentParserService parserService,
      GitHubImporter gitHubImportService,
      ConfluenceImportService confluenceImportService,
      MondayImportService mondayImportService,
      S3ImportService s3ImportService,
      UrlLinksImportService urlLinksImportService,
      ImportRecordS3Repository importRecordRepository,
      AgenticRetrievalPipeline agenticRetrievalPipeline) {
    this.vectorStoreRegistry = vectorStoreRegistry;
    this.documentRegistry = documentRegistry;
    this.parserService = parserService;
    this.gitHubImportService = gitHubImportService;
    this.confluenceImportService = confluenceImportService;
    this.mondayImportService = mondayImportService;
    this.s3ImportService = s3ImportService;
    this.urlLinksImportService = urlLinksImportService;
    this.importRecordRepository = importRecordRepository;
    this.agenticRetrievalPipeline = agenticRetrievalPipeline;
  }

  public Mono<List<DocumentEntry>> listDocuments(String storeId) {
    return Mono.fromCallable(() -> documentRegistry.getDocuments(storeId))
        .subscribeOn(Schedulers.boundedElastic());
  }

  private static final long MAX_UPLOAD_SIZE_BYTES = 12L * 1024 * 1024;

  public Mono<List<FileUploadResult>> uploadFiles(String storeId, List<FilePart> files) {
    return Flux.fromIterable(files)
        .flatMapSequential(filePart -> DataBufferUtils.join(filePart.content())
            .map(buffer -> {
              byte[] bytes = new byte[buffer.readableByteCount()];
              buffer.read(bytes);
              DataBufferUtils.release(buffer);
              return Map.entry(filePart.filename(), bytes);
            })
        )
        .collectList()
        .flatMap(fileBytes -> {
          long totalSize = fileBytes.stream().mapToLong(e -> e.getValue().length).sum();
          if (totalSize > MAX_UPLOAD_SIZE_BYTES) {
            return Mono.error(new IllegalArgumentException(
                "O tamanho total dos arquivos (" + (totalSize / (1024 * 1024)) + "MB) excede o limite de 12MB"));
          }
          return Flux.fromIterable(fileBytes)
              .flatMapSequential(entry ->
                  parserService.parseTika(entry.getValue(), entry.getKey())
                      .flatMap(docs -> Mono.fromCallable(() -> {
                        addAndRegister(storeId, docs);
                        return new FileUploadResult(entry.getKey(), true, docs.size(), null);
                      }).subscribeOn(Schedulers.boundedElastic()))
                      .onErrorResume(e -> Mono.just(
                          new FileUploadResult(entry.getKey(), false, 0, e.getMessage())))
              )
              .collectList();
        });
  }

  public Mono<List<DocumentEntry>> uploadFile(String storeId, FilePart filePart) {
    return parserService.parse(filePart)
        .flatMap(docs -> Mono.fromCallable(() -> {
          addAndRegister(storeId, docs);
          return documentRegistry.getDocuments(storeId);
        }).subscribeOn(Schedulers.boundedElastic()));
  }

  public Mono<List<DocumentEntry>> importFromGitHub(
      String storeId, String repoUrl, String branch, List<String> folders, String importedBy) {
    return gitHubImportService.importFromGitHub(repoUrl, branch, folders)
        .flatMap(docs -> Mono.fromCallable(() -> {
          addAndRegister(storeId, docs);
          importRecordRepository.save(new DocumentImportRecord(
              UUID.randomUUID().toString(),
              extractRepoName(repoUrl),
              Instant.now(),
              "github",
              importedBy,
              storeId,
              Map.of(
                  "repoUrl", repoUrl,
                  "branch", branch,
                  "folders", String.join(",", folders)
              )
          ));
          return documentRegistry.getDocuments(storeId);
        }).subscribeOn(Schedulers.boundedElastic()));
  }

  public Mono<ConfluenceImportResult> importFromConfluence(String storeId, String spaceKey, String importedBy) {
    return confluenceImportService.importFromSpace(spaceKey)
        .flatMap(result -> storeConfluenceResult(storeId, result, new DocumentImportRecord(
            UUID.randomUUID().toString(),
            "Space: " + spaceKey,
            Instant.now(),
            "confluence",
            importedBy,
            storeId,
            Map.of("spaceKey", spaceKey)
        )));
  }

  public Mono<ConfluenceImportResult> importFromConfluencePages(
      String storeId, String spaceKey, List<String> pageIds, String importedBy) {
    return confluenceImportService.importSpecificPages(spaceKey, pageIds)
        .flatMap(result -> storeConfluenceResult(storeId, result, new DocumentImportRecord(
            UUID.randomUUID().toString(),
            "Space: " + spaceKey + " (" + pageIds.size() + " page(s))",
            Instant.now(),
            "confluence",
            importedBy,
            storeId,
            Map.of("spaceKey", spaceKey, "pageIds", String.join(",", pageIds))
        )));
  }

  private Mono<ConfluenceImportResult> storeConfluenceResult(
      String storeId, ConfluenceImportResult result, DocumentImportRecord record) {
    return Mono.fromCallable(() -> {
      addAndRegister(storeId, result.documents());
      importRecordRepository.save(record);
      return new ConfluenceImportResult(
          result.pagesProcessed(),
          result.pagesIngested(),
          result.chunksIngested(),
          result.errors(),
          List.of());
    }).subscribeOn(Schedulers.boundedElastic());
  }

  public Mono<MondayImportResult> importFromMonday(
      String storeId, String boardId, List<String> itemIds, String importedBy) {
    Mono<MondayImportResult> importMono = itemIds.isEmpty()
        ? mondayImportService.importFromBoard(boardId)
        : mondayImportService.importFromItems(boardId, itemIds);
    return importMono
        .flatMap(result -> Mono.fromCallable(() -> {
          addAndRegister(storeId, result.documents());
          boolean hasItems = !itemIds.isEmpty();
          importRecordRepository.save(new DocumentImportRecord(
              UUID.randomUUID().toString(),
              hasItems
                  ? "Monday Board: " + boardId + " (" + itemIds.size() + " item(s))"
                  : "Monday Board: " + boardId,
              Instant.now(),
              "monday",
              importedBy,
              storeId,
              hasItems
                  ? Map.of("boardId", boardId, "itemIds", String.join(",", itemIds))
                  : Map.of("boardId", boardId)
          ));
          return new MondayImportResult(
              result.itemsProcessed(),
              result.itemsIngested(),
              result.chunksIngested(),
              result.errors(),
              List.of());
        }).subscribeOn(Schedulers.boundedElastic()));
  }

  public Mono<S3ImportResult> importFromS3(
      String storeId, String bucketName, String prefix, List<String> extensions, String importedBy) {
    return s3ImportService.importFromBucket(bucketName, prefix, extensions)
        .flatMap(result -> Mono.fromCallable(() -> {
          addAndRegister(storeId, result.documents());
          importRecordRepository.save(new DocumentImportRecord(
              UUID.randomUUID().toString(),
              "s3://" + bucketName + (prefix.isBlank() ? "" : "/" + prefix),
              Instant.now(),
              "s3",
              importedBy,
              storeId,
              Map.of(
                  "bucket", bucketName,
                  "prefix", prefix,
                  "extensions", String.join(",", extensions)
              )
          ));
          return new S3ImportResult(
              result.filesProcessed(),
              result.filesIngested(),
              result.chunksIngested(),
              result.errors(),
              List.of());
        }).subscribeOn(Schedulers.boundedElastic()));
  }

  public Mono<UrlLinksImportResult> importFromUrls(String storeId, List<String> urls, String importedBy) {
    return urlLinksImportService.importFromUrls(urls)
        .flatMap(result -> Mono.fromCallable(() -> {
          addAndRegister(storeId, result.documents());
          importRecordRepository.save(new DocumentImportRecord(
              UUID.randomUUID().toString(),
              "URL Links (" + urls.size() + " link(s))",
              Instant.now(),
              "url-links",
              importedBy,
              storeId,
              Map.of("urls", String.join(",", urls))
          ));
          return new UrlLinksImportResult(
              result.totalProcessed(),
              result.succeeded(),
              result.failed(),
              result.entries(),
              List.of());
        }).subscribeOn(Schedulers.boundedElastic()));
  }

  public Mono<List<DocumentEntry>> deleteDocuments(String storeId, List<String> ids) {
    return Mono.fromCallable(() -> {
      removeAndUnregister(storeId, ids);
      return documentRegistry.getDocuments(storeId);
    }).subscribeOn(Schedulers.boundedElastic());
  }

  /** Used by the admin search panel (via {@link io.tonyblack10.aiplayground.rag.web.RagManagementController}). */
  public Mono<List<Document>> semanticSearch(
      String storeId, String query, int topK, double similarityThreshold, ValidatedFilter filter) {
    return agenticRetrievalPipeline.retrieve(storeId, query, topK, similarityThreshold, filter);
  }

  /** Used by the {@code searchRagDocuments} MCP tool, with its own cost-aware retrieval profile. */
  public Mono<List<Document>> semanticSearch(
      RetrievalProfile profile, String storeId, String query, int topK,
      double similarityThreshold, ValidatedFilter filter) {
    return agenticRetrievalPipeline.retrieve(profile, storeId, query, topK, similarityThreshold, filter);
  }

  /** Adds documents to the store and the registry, and drops any cached MCP results for it. No-op when {@code docs} is empty. */
  private void addAndRegister(String storeId, List<Document> docs) {
    if (docs.isEmpty()) {
      return;
    }
    VectorStore store = vectorStoreRegistry.getStore(storeId);
    store.add(docs);
    documentRegistry.register(storeId, docs);
    agenticRetrievalPipeline.invalidateStoreCache(storeId);
  }

  /** Removes documents from the store and the registry, and drops any cached MCP results for it. */
  private void removeAndUnregister(String storeId, List<String> ids) {
    VectorStore store = vectorStoreRegistry.getStore(storeId);
    store.delete(ids);
    documentRegistry.remove(storeId, ids);
    agenticRetrievalPipeline.invalidateStoreCache(storeId);
  }

  private String extractRepoName(String repoUrl) {
    String normalized = repoUrl.trim().replaceAll("/$", "").replace(".git", "");
    int lastSlash = normalized.lastIndexOf('/');
    int lastColon = normalized.lastIndexOf(':');
    int start = Math.max(lastSlash, lastColon);
    return start >= 0 ? normalized.substring(start + 1) : normalized;
  }
}
