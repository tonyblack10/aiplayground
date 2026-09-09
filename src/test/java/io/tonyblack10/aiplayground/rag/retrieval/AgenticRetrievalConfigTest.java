package io.tonyblack10.aiplayground.rag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.preretrieval.query.expansion.MultiQueryExpander;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.ai.rag.retrieval.join.ConcatenationDocumentJoiner;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies the {@code app.rag.agentic.*} conditional beans in {@link AgenticRetrievalConfig}
 * appear/disappear as expected across toggle combinations, without needing a real OpenAI
 * connection (a stub {@link ChatClient.Builder} bean stands in for the autoconfigured one).
 */
class AgenticRetrievalConfigTest {

  private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
      .withUserConfiguration(StubChatClientBuilderConfig.class, AgenticRetrievalConfig.class);

  @Test
  void defaultsEnableRewriteAndDedupOnlyAsLlmBackedBeans() {
    contextRunner.run(context -> {
      assertThat(context).hasSingleBean(RewriteQueryTransformer.class);
      assertThat(context).doesNotHaveBean(MultiQueryExpander.class);
      assertThat(context).hasSingleBean(ConcatenationDocumentJoiner.class);
    });
  }

  @Test
  void multiQueryEnabledRegistersExpanderBean() {
    contextRunner.withPropertyValues("app.rag.agentic.multi-query.enabled=true").run(context -> {
      assertThat(context).hasSingleBean(MultiQueryExpander.class);
    });
  }

  @Test
  void queryRewriteDisabledRemovesTransformerBean() {
    contextRunner.withPropertyValues("app.rag.agentic.query-rewrite.enabled=false").run(context -> {
      assertThat(context).doesNotHaveBean(RewriteQueryTransformer.class);
    });
  }

  @Configuration
  static class StubChatClientBuilderConfig {

    @Bean
    ChatClient.Builder chatClientBuilder() {
      return ChatClient.builder(org.mockito.Mockito.mock(org.springframework.ai.chat.model.ChatModel.class));
    }
  }
}
