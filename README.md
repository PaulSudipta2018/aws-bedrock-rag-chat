# Bedrock RAG Chat

Production-grade RAG chat backend built with Amazon Bedrock and Spring Boot.
Multi-turn conversation memory, token streaming, guardrails, circuit breaker, and per-request cost tracking.

## Features

### Phase 1 — Retrieval & Resilience
- RAG via Bedrock Knowledge Bases (Retrieve API) — semantic vector search, top-N chunks with relevance scores
- Guardrails — PII masking, prompt attack detection, denied topic blocking on both input and output
- Circuit breaker with automatic fallback to secondary model (Resilience4j)
- Per-request token cost tracking pushed to CloudWatch via Micrometer
- MDC request tracing — `X-Trace-Id` header propagated through every log line
- Audit trail — every guardrail trigger and answered request persisted to DynamoDB with 90-day TTL

### Phase 2 — Streaming & Memory
- Multi-turn conversation memory — history stored in DynamoDB, injected as typed Converse API messages
- Token streaming via Bedrock `converseStream` API — SSE endpoint, tokens pushed to browser as they arrive
- Structured prompt format — system instruction, history, and context passed as typed SDK objects (not flat strings)
- Session management — server-generated UUID session IDs, reusable across requests
- Rate limiting — 10 requests/min per session or IP using Bucket4j token bucket (greedy refill)
- Global exception handler — maps service exceptions to HTTP status codes with traceId correlation
- Demo UI — vanilla HTML/JS chat interface served from `/`, streaming toggle, source citations, token cost display

## API

| Method   | Path                          | Description                                      |
|----------|-------------------------------|--------------------------------------------------|
| `POST`   | `/api/rag/ask`                | Session-aware Q&A with full guardrail pipeline   |
| `POST`   | `/api/rag/stream`             | Same pipeline, tokens streamed via SSE           |
| `POST`   | `/api/chat/{sessionId}`       | Multi-turn conversation with DynamoDB history    |
| `GET`    | `/api/chat/{sessionId}/history` | Retrieve conversation history for a session    |
| `DELETE` | `/api/chat/{sessionId}`       | Clear conversation history for a session         |
| `GET`    | `/api/health/guardrail`       | Guardrail availability probe                     |

### POST /api/rag/ask

```json
// Request — omit sessionId to start a new session
{ "message": "What is the difference between S3 Standard and S3-IA?", "sessionId": "optional-existing-session-id" }

// Response
{
  "answer": "S3 Standard is designed for frequently accessed data...",
  "sources": ["Most relevant chunk", "Second most relevant chunk"],
  "sessionId": "f3a1c2d4-8b2e-4f1a-9c3d-7e5b6a4f2c1d",
  "blocked": false,
  "blockReason": null,
  "tokenUsage": { "inputTokens": 412, "outputTokens": 87, "estimatedCostUsd": "$0.000046" }
}
```

### POST /api/rag/stream

Same request body as `/api/rag/ask`. Returns an SSE stream:

```
data: {"type":"token","text":"S3 Standard "}
data: {"type":"token","text":"is designed for "}
data: {"type":"usage","inputTokens":412,"outputTokens":87,"estimatedCostUsd":"$0.000046"}
data: {"type":"sources","sources":["chunk 1","chunk 2"]}
data: {"type":"done","sessionId":"f3a1c2d4-..."}
```

## Demo UI

Start the app and open `http://localhost:8080` — no build step, no npm.

- Toggle streaming on/off in the footer
- Session ID displayed in full below the header with a copy button
- Sources shown as a collapsible ranked list below each answer
- Token cost shown per response

## Stack

| Layer | Technology |
|---|---|
| Runtime | Java 21, Spring Boot 4.0.6 |
| AI / RAG | AWS Bedrock Knowledge Bases, Amazon Nova Lite (primary), Nova Micro (fallback) |
| Resilience | Resilience4j — circuit breaker, retry, time limiter |
| Rate limiting | Bucket4j 8.10.1 — in-memory token bucket |
| Persistence | DynamoDB — chat history, audit log |
| Metrics | Micrometer + CloudWatch |
| Streaming | Bedrock `converseStream`, Spring `SseEmitter`, Java 21 virtual threads |

## Configuration

Fill in `src/main/resources/application.yml`:

```yaml
aws:
  region: <your-region>
bedrock:
  system-instruction: "You are a helpful assistant..."
  model:
    primary: apac.amazon.nova-lite-v1:0
    fallback: apac.amazon.nova-micro-v1:0
  knowledgebase:
    id: <your-kb-id>
  guardrail:
    id: <your-guardrail-id>
    version: "1"
dynamodb:
  table:
    chat-history: chat-history
    audit-log: audit-log
```

Credentials are resolved via the AWS Default Credentials Provider chain — env vars, `~/.aws/credentials`, or IAM role (ECS/EC2).

