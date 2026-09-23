package io.tonyblack10.aiplayground.rag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.rag.Query;

class RewriteAndExpandQueryExpanderTest {

  @Test
  void singleCallProducesRewrittenQueryFollowedByVariants() {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);

    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callResponseSpec);
    when(callResponseSpec.entity(RewriteAndExpandQueryExpander.Result.class)).thenReturn(
        new RewriteAndExpandQueryExpander.Result("rewritten query", List.of("variant one", "variant two")));

    RewriteAndExpandQueryExpander expander = new RewriteAndExpandQueryExpander(chatClient, 2);
    List<Query> result = expander.expand(new Query("original query"));

    assertThat(result).extracting(Query::text)
        .containsExactly("rewritten query", "variant one", "variant two");
    org.mockito.Mockito.verify(chatClient, org.mockito.Mockito.times(1)).prompt();
  }

  @Test
  void failsOpenWhenLlmCallThrows() {
    ChatClient chatClient = mock(ChatClient.class);
    when(chatClient.prompt()).thenThrow(new RuntimeException("model unavailable"));

    RewriteAndExpandQueryExpander expander = new RewriteAndExpandQueryExpander(chatClient, 2);
    Query original = new Query("original query");
    List<Query> result = expander.expand(original);

    assertThat(result).containsExactly(original);
  }

  @Test
  void failsOpenWhenResultHasNoRewrittenText() {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);

    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callResponseSpec);
    when(callResponseSpec.entity(RewriteAndExpandQueryExpander.Result.class)).thenReturn(null);

    RewriteAndExpandQueryExpander expander = new RewriteAndExpandQueryExpander(chatClient, 2);
    Query original = new Query("original query");
    List<Query> result = expander.expand(original);

    assertThat(result).containsExactly(original);
  }
}
