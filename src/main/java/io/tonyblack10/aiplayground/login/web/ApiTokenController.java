package io.tonyblack10.aiplayground.login.web;

import io.tonyblack10.aiplayground.config.FrontendProperties;
import io.tonyblack10.aiplayground.config.security.JwtService;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Controller
@RequestMapping("/api-token")
@EnableConfigurationProperties(FrontendProperties.class)
public class ApiTokenController {

    private static final String MCP_SERVER_NAME = "aiplayground-rag";

    private final JwtService jwtService;
    private final FrontendProperties frontendProperties;

    public ApiTokenController(JwtService jwtService, FrontendProperties frontendProperties) {
        this.jwtService = jwtService;
        this.frontendProperties = frontendProperties;
    }

    @GetMapping
    public Mono<String> tokenPage(Authentication authentication, Model model,
                                  ServerWebExchange exchange) {
        model.addAttribute("username", authentication.getName());
        model.addAttribute("authorities", authentication.getAuthorities());
        model.addAttribute("mcpServerUrl", resolveMcpServerUrl(exchange));
        return Mono.just("api-token");
    }

    @PostMapping("/generate")
    @ResponseBody
    public Mono<Map<String, String>> generateToken(Authentication authentication) {
        String token = jwtService.generateToken(authentication);
        return Mono.just(Map.of("token", token));
    }

    /**
     * Same token generation as {@link #generateToken}, but for programmatic/external
     * clients: authentication happens via the standard HTTP {@code Authorization: Basic}
     * header (see {@code apiTokenBasicAuthFilterChain} in {@code SecurityConfig}) instead
     * of the browser session, and the response body is the ready-to-use MCP client
     * configuration JSON rather than the bare token.
     */
    @PostMapping("/generate-basic")
    @ResponseBody
    public Mono<Map<String, Object>> generateTokenBasicAuth(Authentication authentication, ServerWebExchange exchange) {
        String token = jwtService.generateToken(authentication);
        Map<String, Object> serverConfig = Map.of(
                "url", resolveMcpServerUrl(exchange),
                "headers", Map.of("Authorization", "Bearer " + token)
        );
        return Mono.just(Map.of("mcpServers", Map.of(MCP_SERVER_NAME, serverConfig)));
    }

    private String resolveMcpServerUrl(ServerWebExchange exchange) {
        String baseUrl = frontendProperties.getBaseUrl();
        if (baseUrl.isBlank()) {
            var uri = exchange.getRequest().getURI();
            baseUrl = uri.getScheme() + "://" + uri.getAuthority();
        }
        return baseUrl + "/mcp";
    }
}
