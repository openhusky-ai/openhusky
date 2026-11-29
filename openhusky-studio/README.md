# `openhusky-studio`

Pure JDK 21 web workbench daemon (`com.sun.net.httpserver.HttpServer` + Virtual Threads + SQLite FTS5 + AG-UI v1.0) paired with a React 19 + Vite + TypeScript + Tailwind CSS UI.

## Features

- **Zero-Framework Backend**: Pure JDK 21 HTTP server, virtual-thread executor, `ReentrantLock` concurrency, and SQLite + FTS5 persistence via `openhusky-session-sqlite`.
- **Two Orthogonal Profiles**:
  - `coding-ops`: Sandboxed workspace (`read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`), skills mounted into `.skills/`, `AGENTS.md` project instructions, read-only `research_subagent`, and optional `mcp.json` tools.
  - `business-support`: Zero shell/filesystem access, `return-policy` SOP skill, and `@Tool` commerce services (`lookup_product`, `lookup_order`, `add_to_cart`, `issue_refund`) emitting live RFC 6902 `STATE_DELTA` patches.
- **Zero-Key Offline Demo Mode (`demo-mock`)**: Always available alongside auto-discovered Google Gemini (`GOOGLE_AI_STUDIO_API_KEY`), LiteLLM (`LITELLM_BASE_URL` + `LITELLM_API_KEY`), OpenAI (`OPENAI_API_KEY`), and Anthropic (`ANTHROPIC_API_KEY`) models.
- **Full Workbench Controls**: Live Model & `ReasoningEffort` switching, 4-mode Permission Policy switcher (`read-only`, `approval-required`, `auto-accept-edits`, `full-access`), inline HITL approval cards, mid-run Steer & Abort, Tree Fork & Time-Travel Rewind, FTS5 session search, Workspace file inspector, Skills & MCP inspector, and projected State & Token Usage inspector.

## Running Locally

```bash
# Build frontend assets into src/main/resources/static/ (only needed when editing web/)
cd openhusky-studio/web && pnpm install && pnpm run build && cd ../..

# Launch the JDK 21 daemon
./mvnw -pl openhusky-studio -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.studio.StudioMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-studio-ws"
```

Open `http://127.0.0.1:3080` in your browser.
