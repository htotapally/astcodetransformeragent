# AST Code Transformer Agent (`ast-code-transformer-agent`)

A neuro-symbolic **A2A (Agent-to-Agent)** microservice built with **Spring Boot 3**, **Java 21 (Virtual Threads)**, **JavaParser**, **Maven/ArchUnit**, and **OpenTelemetry + Langfuse**.

It refactors legacy Java codebases (such as migrating `@Autowired` field injection and inline JDBC queries to constructor injection and repository layers) by pairing tiered LLM code generation with deterministic AST guardrails and automated build/architecture verification gates.

---

## Architecture Overview

```text
                        ┌───────────────────────────────────────┐
                        │   A2A Client / Governance Orchestrator │
                        │      POST /a2a (W3C traceparent)      │
                        └───────────────────┬───────────────────┘
                                            │
                                            ▼
┌───────────────────────────────────────────────────────────────────────────────────────┐
│                          ast-code-transformer-agent (Java 21)                         │
│                                                                                       │
│  ┌─────────────────────────┐      ┌────────────────────────────────────────────────┐  │
│  │  RepoContextCollector   │      │           Tiered LLM Router (Bifrost)          │  │
│  │  • CONVENTIONS.md / RAG │─────►│  Attempt 1 (edge)     -> Local 3B (Jetson)     │  │
│  │  • Relevant Collaborators│      │  Attempt 2 (heavy)    -> Local 7B (Workstation)│  │
│  │  • Token Budget Cap     │      │  Attempt 3 (frontier) -> Escalated / Cloud     │  │
│  └─────────────────────────┘      └───────────────────────┬────────────────────────┘  │
│                                                           │                           │
│                                                           ▼                           │
│  ┌─────────────────────────────────────────────────────────────────────────────────┐  │
│  │                       Deterministic Guardrail & Gate Loop                       │  │
│  │                                                                                 │  │
│  │  1. AstCodeSanitizer (JavaParser)                                               │  │
│  │     • Aligns package declaration & top-level public type name                   │  │
│  │     • Auto-heals missing Java, Spring, SLF4J, JUnit, and project imports        │  │
│  │     • Promotes duplicate nested DTO/record types into shared model classes      │  │
│  │                                       │                                         │  │
│  │                                       ▼                                         │  │
│  │  2. MavenBuildVerificationAgent                                                 │  │
│  │     • Runs `sh ./mvnw test -B` + `ArchitectureGuardrailTest` (ArchUnit)         │  │
│  │     • Captures compiler/ArchUnit failures for retry prompts & RescueEpisodes    │  │
│  └─────────────────────────────────────────────────────────────────────────────────┘  │
└───────────────────────────────────────────┬───────────────────────────────────────────┘
                                            │ OTLP Traces (Context.taskWrapping)
                                            ▼
                         ┌─────────────────────────────────────┐
                         │   Langfuse UI (Graph & Trace View)  │
                         │  • Unified multi-agent topology     │
                         │  • RescueEpisode & token telemetry  │
                         └─────────────────────────────────────┘
```

### Key Components

* **`CodeTransformerAgent`**: Orchestrates multi-step `ArchitecturePlan` execution across bounded virtual threads (`OTEL_VIRTUAL_EXECUTOR`), escalating across `edge` -> `heavy` -> `frontier` tiers on verification failures and recording `RescueEpisode` telemetry.
* **`RepoContextCollector`**: Collects `CONVENTIONS.md` / RAG guidance and directly referenced collaborator classes while enforcing a character/token budget so local and rate-limited models stay fast.
* **`TargetFileGenerator` & `AstCodeSanitizer`**: Extracts fenced Java code blocks, validates syntax via **JavaParser**, enforces `package` and top-level type naming, auto-injects common/project imports, and promotes duplicate nested records into shared domain models.
* **`MavenBuildVerificationAgent`**: Executes `sh ./mvnw compile -B` or `sh ./mvnw test -B` (including `ArchitectureGuardrailTest` ArchUnit rules) inside the mounted target repository.
* **`BifrostGrokRouter`**: OpenAI-compatible HTTP client routing tiered chat requests through **Bifrost AI Gateway** with retry handling and OpenTelemetry generation spans.

---

## Prerequisites & Stack Dependencies

* **Docker & Docker Compose**
* **Bifrost AI Gateway** reachable on the shared Docker network (`http://mcp-bifrost-gateway:8080/v1`)
* **Langfuse + OpenTelemetry Collector** (`http://langfuse-langfuse-web-1:3000/api/public/otel/v1/traces`)
* Target Java/Maven repository mounted at `/repos` (e.g., `C:\Users\htota\mcp\spring-di-refactor-slice` -> `/repos/spring-di-refactor-slice`)

### Configuration (`src/main/resources/application.yml`)

```yaml
spring:
  application:
    name: code-transformer-agent
  threads:
    virtual:
      enabled: true
  mvc:
    async:
      request-timeout: 1800000

management:
  tracing:
    sampling:
      probability: 1.0
  otlp:
    tracing:
      endpoint: ${LANGFUSE_OTLP_ENDPOINT:http://langfuse-langfuse-web-1:3000/api/public/otel/v1/traces}
      headers:
        Authorization: "${LANGFUSE_AUTH_HEADER:}"

agent:
  llm:
    bifrost-base-url: ${BIFROST_BASE_URL:http://mcp-bifrost-gateway:8080/v1}
    tiers:
      edge: ollama/qwen2.5-coder3b-8k:latest
      heavy: ollama/qwen2.5-coder:7b
      frontier: ollama/qwen2.5-coder:7b
```

---

## How to Build & Run

### 1. Start the Agent Container
```powershell
cd C:\Users\htota\mcp\ast-code-transformer-agent
docker compose up -d --build
```

### 2. Reset the Target Test Repository (`spring-di-refactor-slice`)
Ensure the target repository is in a clean baseline state before triggering a run:
```powershell
cd C:\Users\htota\mcp\spring-di-refactor-slice
git checkout -- src/
git clean -fd
```

### 3. Trigger the A2A Refactoring & Verification Run
Send an A2A `SendMessage` JSON-RPC request to `http://localhost:8086/a2a` with `gate = "test"` so unit tests and `ArchitectureGuardrailTest` run automatically:

```powershell
$a2aRequest = @{
    jsonrpc = "2.0"
    id = "refactor-spring-di-003"
    method = "SendMessage"
    params = @{
        message = @{
            messageId = "msg-003"
            role = "user"
            parts = @(
                @{
                    data = @{
                        repoDir = "/repos/spring-di-refactor-slice"
                        goal = "Refactor legacy Spring DI anti-patterns to constructor injection, extract JDBC persistence into OrderReportRepository, replace System.out/printStackTrace with SLF4J, and pass all tests including ArchitectureGuardrailTest"
                        steps = @(
                            @{
                                step = 1
                                name = "Refactor DI, extract OrderReportRepository, update tests, and pass ArchitectureGuardrailTest"
                                gate = "test"
                                targets = @(
                                    "src/main/java/com/example/demo/repository/OrderReportRepository.java",
                                    "src/main/java/com/example/demo/legacy/LegacyOrderReportService.java",
                                    "src/main/java/com/example/demo/service/OrderService.java",
                                    "src/test/java/com/example/demo/service/OrderServiceTest.java"
                                )
                                instructions = @{
                                    "src/main/java/com/example/demo/repository/OrderReportRepository.java" = "Create a @Repository class named OrderReportRepository encapsulating all JDBC/SQL queries previously in LegacyOrderReportService. Inject any @Value properties ONLY via constructor parameters (NEVER @Value on fields). Use SLF4J Logger instead of System.out or printStackTrace."
                                    "src/main/java/com/example/demo/legacy/LegacyOrderReportService.java" = "Refactor LegacyOrderReportService to use constructor injection with private final OrderReportRepository (no @Autowired field injection and no zero-arg constructor). Remove all java.sql/javax.sql/JDBC code, reuse OrderSummary (do not declare a duplicate nested OrderSummary), and replace System.out/printStackTrace with SLF4J Logger."
                                    "src/main/java/com/example/demo/service/OrderService.java" = "Refactor OrderService to declare a parameterized constructor receiving its collaborator dependencies (LegacyOrderReportService) as private final fields—NO zero-arg constructor, NO field injection, NO JDBC/SQL usage, and SLF4J logging only."
                                    "src/test/java/com/example/demo/service/OrderServiceTest.java" = "Update unit tests to instantiate or mock OrderReportRepository, LegacyOrderReportService, and OrderService via constructor injection using OrderSummary, and ensure all tests including ArchitectureGuardrailTest pass."
                                }
                            }
                        )
                    }
                }
            )
        }
    }
} | ConvertTo-Json -Depth 10

$response = Invoke-RestMethod `
    -Uri "http://localhost:8086/a2a" `
    -Method Post `
    -Headers @{ "A2A-Version" = "1.0" } `
    -ContentType "application/json" `
    -TimeoutSec 1800 `
    -Body $a2aRequest
$response | ConvertTo-Json -Depth 10
```    
