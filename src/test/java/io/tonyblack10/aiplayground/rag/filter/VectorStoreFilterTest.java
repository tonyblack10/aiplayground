package io.tonyblack10.aiplayground.rag.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.tonyblack10.aiplayground.config.rag.vectorstore.RedisVectorStoreProperties;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Condition;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Logic;
import io.tonyblack10.aiplayground.rag.filter.SearchFilter.Operator;
import io.tonyblack10.aiplayground.rag.model.VectorStoreInfo;
import io.tonyblack10.aiplayground.rag.service.VectorStoreRegistry;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

class VectorStoreFilterTest {

  private static SearchFilter filter(Logic logic, Condition... conditions) {
    return new SearchFilter(logic, List.of(conditions));
  }

  private static SearchFilter filter(Condition... conditions) {
    return filter(null, conditions);
  }

  @Test
  void buildsAndOfConditionsByDefault() {
    SearchFilter filter = filter(
        new Condition("source", Operator.EQ, "readme.md"),
        new Condition("year", Operator.GTE, 2024));

    ValidatedFilter result = new SimpleStoreFilter(filter).toValidatedFilter();

    FilterExpressionBuilder b = new FilterExpressionBuilder();
    assertThat(result.expression()).isEqualTo(b.and(b.eq("source", "readme.md"), b.gte("year", 2024)).build());
    assertThat(result.canonical()).isEqualTo(result.expression().toString());
  }

  @Test
  void buildsOrWithInOperator() {
    SearchFilter filter = filter(Logic.OR,
        new Condition("source", Operator.IN, List.of("a.md", "b.md")),
        new Condition("lang", Operator.NE, "pt"));

    ValidatedFilter result = new PgVectorStoreFilter(filter).toValidatedFilter();

    FilterExpressionBuilder b = new FilterExpressionBuilder();
    assertThat(result.expression())
        .isEqualTo(b.or(b.in("source", List.<Object>of("a.md", "b.md")), b.ne("lang", "pt")).build());
  }

  @Test
  void rejectsUnsafeKeys() {
    for (String key : List.of("a'b", "x.y", "1abc", "a b", "")) {
      SearchFilter filter = filter(new Condition(key, Operator.EQ, "v"));
      assertThatThrownBy(() -> new SimpleStoreFilter(filter).toValidatedFilter())
          .as("key %s", key)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Invalid filter key");
    }
  }

  @Test
  void rejectsInvalidShapes() {
    Condition ok = new Condition("source", Operator.EQ, "v");
    assertThatThrownBy(() -> new SimpleStoreFilter(new SearchFilter(null, List.of())).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SimpleStoreFilter(
        new SearchFilter(null, Collections.nCopies(11, ok))).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SimpleStoreFilter(
        filter(new Condition("source", Operator.EQ, List.of("a")))).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SimpleStoreFilter(
        filter(new Condition("year", Operator.GT, "2024"))).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requires a number");
    assertThatThrownBy(() -> new SimpleStoreFilter(
        filter(new Condition("source", Operator.IN, List.of()))).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SimpleStoreFilter(
        filter(new Condition("source", Operator.EQ, "x".repeat(257)))).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void redisAcceptsOnlyIndexedFieldsWithSupportedOperators() {
    Map<String, String> indexed = Map.of("source", "TAG", "year", "NUMERIC");

    assertThat(new RedisStoreFilter(filter(
        new Condition("source", Operator.IN, List.of("a.md")),
        new Condition("year", Operator.LT, 2025)), indexed).toValidatedFilter())
        .isNotNull();

    assertThatThrownBy(() -> new RedisStoreFilter(
        filter(new Condition("title", Operator.EQ, "x")), indexed).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not indexed");
    assertThatThrownBy(() -> new RedisStoreFilter(
        filter(new Condition("source", Operator.GT, 1)), indexed).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not supported");
    assertThatThrownBy(() -> new RedisStoreFilter(
        filter(new Condition("year", Operator.EQ, "2024")), indexed).toValidatedFilter())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requires a number");
  }

  @Test
  void factoryPicksFilterByStoreType() {
    VectorStoreRegistry registry = mock(VectorStoreRegistry.class);
    when(registry.getStoreInfo("simpleVectorStore"))
        .thenReturn(new VectorStoreInfo("simpleVectorStore", "Simple", "SIMPLE", true, 0));
    when(registry.getStoreInfo("pgVectorStore"))
        .thenReturn(new VectorStoreInfo("pgVectorStore", "Pg", "PGVECTOR", false, 0));
    when(registry.getStoreInfo("redisVectorStore"))
        .thenReturn(new VectorStoreInfo("redisVectorStore", "Redis", "REDIS", false, 0));

    RedisVectorStoreProperties props = new RedisVectorStoreProperties();
    RedisVectorStoreProperties.StoreConfig store = new RedisVectorStoreProperties.StoreConfig();
    store.setName("redisVectorStore");
    RedisVectorStoreProperties.MetadataFieldConfig field = new RedisVectorStoreProperties.MetadataFieldConfig();
    field.setName("source");
    field.setType(RedisVectorStoreProperties.MetadataFieldType.TAG);
    store.setMetadataFields(List.of(field));
    props.setStores(List.of(store));

    VectorStoreFilterFactory factory = new VectorStoreFilterFactory(registry, props);
    SearchFilter filter = filter(new Condition("source", Operator.EQ, "a.md"));

    assertThat(factory.create("simpleVectorStore", filter)).isInstanceOf(SimpleStoreFilter.class);
    assertThat(factory.create("pgVectorStore", filter)).isInstanceOf(PgVectorStoreFilter.class);
    assertThat(factory.create("redisVectorStore", filter)).isInstanceOf(RedisStoreFilter.class);
    assertThat(factory.create("redisVectorStore", filter).toValidatedFilter()).isNotNull();
  }

  @Test
  void parsesUiFilterExpressions() {
    assertThat(ValidatedFilter.parse("  ")).isNull();
    assertThat(ValidatedFilter.parse(" source == 'a.md' ").canonical()).isEqualTo("source == 'a.md'");
    assertThatThrownBy(() -> ValidatedFilter.parse("source ==="))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
