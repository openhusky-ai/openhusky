# `openhusky-examples`

Runnable reference agents built on `openhusky-core`, `openhusky-session`, and `openhusky-ai` to validate end-to-end developer experience.

## Included Examples

- **E-Commerce Shopping Guide Agent** ([EcommerceGuideExample.java](src/main/java/io/github/huskyruntime/examples/ecommerce/EcommerceGuideExample.java)):
  - Parallel-safe product search (`search_products`) with live `ToolCallProgress`
  - Shopping cart state synchronization (`add_to_cart` → `AgentEvent.StateDelta`)
  - Fail-Closed permission policy with Human-in-the-Loop confirmation (`create_order` → `ApprovalRequested` / `ApprovalResolved`)
  - Typed waterfall `ToolInterceptor` hook
  - Runs completely offline via a deterministic scripted provider (no API key required)

## Run Tests

```bash
./mvnw -B -ntp test -pl openhusky-examples
```
