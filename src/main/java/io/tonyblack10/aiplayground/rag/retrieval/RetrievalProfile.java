package io.tonyblack10.aiplayground.rag.retrieval;

/**
 * Distinguishes the retrieval behavior applied by {@link AgenticRetrievalPipeline#retrieve}.
 *
 * <p>{@link #DEFAULT} preserves the pipeline's original always-run-what's-enabled behavior
 * (used by the admin search panel). {@link #MCP} is applied only to the
 * {@code searchRagDocuments} MCP tool: since the caller there is itself an LLM agent that
 * already writes focused queries and may invoke the tool repeatedly inside its own reasoning
 * loop, this profile adds an adaptive, cost-aware gate around the LLM-backed stages and caches
 * results — see {@code app.rag.agentic.profiles.mcp}.
 */
public enum RetrievalProfile {
  DEFAULT,
  MCP
}
