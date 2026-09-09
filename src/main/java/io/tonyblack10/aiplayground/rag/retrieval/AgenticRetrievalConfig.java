package io.tonyblack10.aiplayground.rag.retrieval;

import io.tonyblack10.aiplayground.config.rag.AgenticRetrievalProperties;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.ContentHashDedupPostProcessor;
import io.tonyblack10.aiplayground.rag.retrieval.postprocess.LlmRelevanceFilterPostProcessor;
import org.springframework.ai.chat.client.ChatClient;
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
 * @see AgenticRetrievalPipeline
 */
@Configuration
@EnableConfigurationProperties(AgenticRetrievalProperties.class)
public class AgenticRetrievalConfig {

  @Bean
  @ConditionalOnProperty(
      prefix = "app.rag.agentic.query-rewrite", name = "enabled", havingValue = "true", matchIfMissing = true)
  public RewriteQueryTransformer rewriteQueryTransformer(ChatClient.Builder chatClientBuilder) {
    return RewriteQueryTransformer.builder().chatClientBuilder(chatClientBuilder).build();
  }

  @Bean
  @ConditionalOnProperty(prefix = "app.rag.agentic.multi-query", name = "enabled", havingValue = "true")
  public MultiQueryExpander multiQueryExpander(ChatClient.Builder chatClientBuilder, AgenticRetrievalProperties properties) {
    return MultiQueryExpander.builder()
        .chatClientBuilder(chatClientBuilder)
        .numberOfQueries(properties.getMultiQuery().getCount())
        .includeOriginal(properties.getMultiQuery().isIncludeOriginal())
        .build();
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
        chatClientBuilder.build(),
        properties.getRerank().getMinScore(),
        properties.getRerank().getMaxContentChars());
  }
}
