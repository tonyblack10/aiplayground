package io.tonyblack10.aiplayground.config.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.AsyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import io.tonyblack10.aiplayground.chat.service.tools.UserToolContext;
import io.tonyblack10.aiplayground.rag.mcp.RagSearchMcpTools;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.util.JsonHelper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Configuration
public class McpToolsConfig {

    private static final JsonHelper JSON = new JsonHelper();

    @Bean
    public List<AsyncToolSpecification> ragSearchToolSpecifications(RagSearchMcpTools ragSearchMcpTools) {
        return Arrays.stream(
                MethodToolCallbackProvider.builder()
                    .toolObjects(ragSearchMcpTools)
                    .build()
                    .getToolCallbacks()
            )
            .map(toolCallback -> {
                var tool = McpSchema.Tool.builder(
                        toolCallback.getToolDefinition().name(),
                        JSON.fromJsonToMap(toolCallback.getToolDefinition().inputSchema()))
                    .description(toolCallback.getToolDefinition().description())
                    .build();

                return new AsyncToolSpecification(tool,
                    (transportCtx, request) -> ReactiveSecurityContextHolder.getContext()
                        .mapNotNull(ctx -> UserToolContext.from(ctx.getAuthentication()))
                        .flatMap(userCtx -> invoke(toolCallback, transportCtx, request, userCtx))
                        .switchIfEmpty(Mono.defer(
                            () -> invoke(toolCallback, transportCtx, request, null))));
            })
            .toList();
    }

    private static Mono<McpSchema.CallToolResult> invoke(
            ToolCallback toolCallback,
            McpTransportContext transportCtx,
            McpSchema.CallToolRequest request,
            UserToolContext userCtx) {

        return Mono.fromCallable(() -> {
            Map<String, Object> ctxMap = new HashMap<>();
            ctxMap.put(McpToolUtils.TOOL_CONTEXT_MCP_EXCHANGE_KEY, transportCtx);
            if (userCtx != null) {
                ctxMap.put(UserToolContext.TOOL_CONTEXT_KEY, userCtx);
            }
            try {
                String result = toolCallback.call(
                    JSON.toJson(request.arguments()),
                    new ToolContext(ctxMap));
                return McpSchema.CallToolResult.builder().addTextContent(result).isError(false).build();
            } catch (Exception e) {
                return McpSchema.CallToolResult.builder().addTextContent(e.getMessage()).isError(true).build();
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
