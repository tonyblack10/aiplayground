package io.tonyblack10.aiplayground.rag.retrieval;

import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.ContentHashDedupPostProcessor;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.LlmRelevanceFilterPostProcessor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.retrieval.join.ConcatenationDocumentJoiner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the singleton stages of the Agentic RAG retrieval pipeline. Each LLM-backed
 * stage is conditional on its {@code app.rag.agentic.*.enabled} flag so that, when
 * disabled, its {@link ChatClient} and prompt objects are never constructed.
 *
 * <p>Every stage here runs on the app's autoconfigured {@code ChatClient.Builder} (prototype-
 * scoped: each injection point already gets its own clone, see {@code ChatClientAutoConfiguration}),
 * with {@link #withAuxiliaryOptions} / {@link #withRerankOptions} applying a small, deterministic
 * model, {@code temperature=0} and a tight token budget on top of that clone before it's used.
 * That's intentionally done inline rather than as separate {@code @Bean ChatClient.Builder}
 * methods: registering another bean of that exact type would make Spring AI's own
 * {@code @ConditionalOnMissingBean} builder back off, starving every other consumer (e.g.
 * {@code ChatService}) of the plain builder they need. Determinism here is also what makes the
 * {@link RetrievalProfile#MCP} cache in {@link AgenticRetrievalPipeline} safe to use.
 *
 * @see AgenticRetrievalPipeline
 */
@Configuration
@EnableConfigurationProperties(AgenticRetrievalProperties.class)
public class AgenticRetrievalConfig {

  private static ChatClient.Builder withAuxiliaryOptions(ChatClient.Builder builder, AgenticRetrievalProperties properties) {
    return builder.defaultOptions(OpenAiChatOptions.builder()
        .model(properties.getAuxiliary().getModel())
        .temperature(0.0)
        .maxTokens(properties.getAuxiliary().getRewriteExpandMaxTokens()));
  }

  private static ChatClient.Builder withRerankOptions(ChatClient.Builder builder, AgenticRetrievalProperties properties) {
    return builder.defaultOptions(OpenAiChatOptions.builder()
        .model(properties.getAuxiliary().getModel())
        .temperature(0.0)
        .maxTokens(properties.getAuxiliary().getRerankMaxTokens()));
  }

  @Bean
  @ConditionalOnProperty(
      prefix = "app.rag.agentic.query-rewrite", name = "enabled", havingValue = "true", matchIfMissing = true)
  public RewriteQueryTransformer rewriteQueryTransformer(
      ChatClient.Builder chatClientBuilder, AgenticRetrievalProperties properties) {
    return RewriteQueryTransformer.builder()
        .chatClientBuilder(withAuxiliaryOptions(chatClientBuilder, properties))
        .build();
  }

  @Bean
  @ConditionalOnProperty(prefix = "app.rag.agentic.multi-query", name = "enabled", havingValue = "true")
  public MultiQueryExpander multiQueryExpander(
      ChatClient.Builder chatClientBuilder, AgenticRetrievalProperties properties) {
    return MultiQueryExpander.builder()
        .chatClientBuilder(withAuxiliaryOptions(chatClientBuilder, properties))
        .numberOfQueries(properties.getMultiQuery().getCount())
        .includeOriginal(properties.getMultiQuery().isIncludeOriginal())
        .build();
  }

  /**
   * Only built when both rewrite and multi-query are enabled, so the MCP profile's low-confidence
   * path can fold them into a single LLM call instead of two sequential ones.
   */
  @Bean
  @ConditionalOnProperty(prefix = "app.rag.agentic.query-rewrite", name = "enabled", havingValue = "true",
      matchIfMissing = true)
  @ConditionalOnProperty(prefix = "app.rag.agentic.multi-query", name = "enabled", havingValue = "true")
  public RewriteAndExpandQueryExpander rewriteAndExpandQueryExpander(
      ChatClient.Builder chatClientBuilder, AgenticRetrievalProperties properties) {
    return new RewriteAndExpandQueryExpander(
        withAuxiliaryOptions(chatClientBuilder, properties).build(), properties.getMultiQuery().getCount());
  }

  @Bean
  public ConcatenationDocumentJoiner documentJoiner() {
    return new ConcatenationDocumentJoiner();
  }

  @Bean
  public ContentHashDedupPostProcessor contentHashDedupPostProcessor(AgenticRetrievalProperties properties) {
    return new ContentHashDedupPostProcessor(properties.getDedup().getHashPrefixChars());
  }

  @Bean
  @ConditionalOnProperty(prefix = "app.rag.agentic.rerank", name = "enabled", havingValue = "true")
  public LlmRelevanceFilterPostProcessor llmRelevanceFilterPostProcessor(
      ChatClient.Builder chatClientBuilder, AgenticRetrievalProperties properties) {
    return new LlmRelevanceFilterPostProcessor(
        withRerankOptions(chatClientBuilder, properties).build(),
        properties.getRerank().getMinScore(),
        properties.getRerank().getMaxContentChars());
  }
}
