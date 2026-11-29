# `openhusky-examples`

Runnable reference agents built on `openhusky-core`, `openhusky-agui`, `openhusky-skills`, `openhusky-otel`, `openhusky-session`, and `openhusky-ai`.

## Unified Interactive Showcase Web App

Launch both flagship demos inside one pure JDK 21 virtual-thread web portal (`http://localhost:8080`) with zero Spring, Netty, Reactor, or npm build step:

```bash
./mvnw -pl openhusky-examples exec:java
```

Optional flags (`--port=9090`, `--mock`, `--delay-ms=550`):

```bash
./mvnw -pl openhusky-examples exec:java -Dexec.args="--port=9090 --mock"
```

Set any of `OPENHUSKY_API_KEY`, `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `DEEPSEEK_API_KEY`, or `GEMINI_API_KEY` to switch automatically from **Offline Demo** mode to live LLM execution.

### Included Demos in [OpenHuskyShowcaseApp.java](src/main/java/dev/openhusky/examples/showcase/OpenHuskyShowcaseApp.java)

1. **HuskyGear Shop Copilot** (`/shop/api/*`, `/shop/agui/*`)
   - 10-SKU storefront synced live via AG-UI `STATE_DELTA` (`/storefront/cart`, `/storefront/highlightedSkus`, `/storefront/orders`)
   - `PARALLEL_SAFE` discovery (`search_catalog`, `get_product_reviews`, `check_inventory`) with `openhusky:tool_progress`
   - Mid-run steering (`POST /shop/agui/steer`) & cooperative abort (`POST /shop/agui/abort`)
   - Fail-closed HITL checkout approval (`place_order` → `POST /shop/agui/approve`)
   - Typed `ProductComparison` structured output (`POST /shop/api/compare`)

2. **Enterprise Support Desk** (`/support/api/*`, `/support/agui/*`)
   - Multi-tenant brand switcher (**NimbusCloud B2B SaaS** ↔ **TrailPeak Outdoor Retail**)
   - Shared `InMemorySessionStore` with `SessionAccessPolicy.TENANT_ISOLATED` + `AgUiHttpPrincipalResolver` (HTTP `401` / `403` enforcement)
   - Per-tenant `SkillRegistry` (`InMemorySkillSource` + `references/*.md` progressive disclosure)
   - Zero-framework cross-session `CustomerMemorySidecar` (`eventListener` + `systemPromptSupplier` + `@Tool`)
   - Typed `TicketTriage` structured output (`POST /support/api/triage`)
   - Live `openhusky-otel` trace waterfall (`SdkTracerProvider` + in-memory `SpanProcessor` filtered by `openhusky.tenant.id`)

## CLI Reference Example

- **E-Commerce Shopping Guide Agent** ([EcommerceGuideExample.java](src/main/java/dev/openhusky/examples/ecommerce/EcommerceGuideExample.java)):
  - Parallel-safe product search (`search_products`) with live `ToolCallProgress`
  - Shopping cart state synchronization (`add_to_cart` → `AgentEvent.StateDelta`)
  - Fail-Closed permission policy with Human-in-the-Loop confirmation (`create_order` → `ApprovalRequested` / `ApprovalResolved`)
  - Typed waterfall `ToolInterceptor` hook
  - Runs completely offline via a deterministic scripted provider (no API key required)

## Run Tests

```bash
./mvnw -B -ntp test -pl openhusky-examples
```
