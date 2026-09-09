package io.tonyblack10.aiplayground.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot 4 defaults to Jackson 3 and no longer auto-configures a classic Jackson 2
 * {@link ObjectMapper} bean. Several components still use the Jackson 2 API directly
 * (SSE token encoding, Redis chat memory, RAG document/webhook JSON handling), so this
 * restores an equivalent default bean, picking up modules (e.g. JavaTimeModule) via SPI.
 */
@Configuration
public class JacksonConfig {

  @Bean
  public ObjectMapper objectMapper() {
    return new ObjectMapper().findAndRegisterModules();
  }
}
