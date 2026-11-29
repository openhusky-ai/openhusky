# `openhusky-harness`

Coding Agent Harness workbench (`com.sun.net.httpserver.HttpServer` + Virtual Threads + SQLite FTS5 + AG-UI v1.0) paired with a React 19 + Vite + TypeScript + Tailwind CSS UI.

## Features

- **Zero-Framework Backend**: Pure JDK 21 HTTP server, virtual-thread executor, `ReentrantLock` concurrency, and SQLite + FTS5 persistence via `openhusky-session-sqlite`.
- **Coding & Engineering Harness (`coding-ops`)**: Sandboxed workspace (`read_file`, `glob_files`, `grep_files`, `write_file`, `edit_file`, `shell_exec`), skills mounted into `.skills/`, `AGENTS.md` project instructions, read-only `research_subagent`, optional DeepSeek `web_search` / `web_fetch`, and optional `mcp.json` / OAuth 2.1 MCP tools.
- **Zero-Key Offline Demo Mode (`demo-mock`)**: Always available alongside auto-discovered Google Gemini (`GOOGLE_AI_STUDIO_API_KEY`), LiteLLM (`LITELLM_BASE_URL` + `LITELLM_API_KEY`), OpenAI (`OPENAI_API_KEY`), and Anthropic (`ANTHROPIC_API_KEY`) models, plus hot-reloadable UI provider configuration.
- **Full Workbench Controls**: Live Model & `ReasoningEffort` switching, 4-mode Permission Policy switcher (`read-only`, `approval-required`, `auto-accept-edits`, `full-access`), inline HITL approval cards, mid-run Steer & Abort, Tree Fork & Time-Travel Rewind, FTS5 session search, Workspace file inspector, Skills & MCP inspector, and Context/Token Usage inspector.
- **Backward Compatibility**: Preserves `.openhusky/` workspace data (`studio.db`, `studio-settings.json`, `studio-oauth-tokens.json`, plus `.husky/` auto-migration), accepts `OPENHUSKY_HARNESS_*` with fallback to `OPENHUSKY_STUDIO_*` and `HUSKY_STUDIO_*`, and gracefully maps legacy `business-support` sessions to `coding-ops`.

## Running Locally

```bash
# Build frontend assets into src/main/resources/static/ (only needed when editing web/)
cd openhusky-harness/web && pnpm install && pnpm run build && cd ../..

# Launch the JDK 21 daemon
./mvnw -pl openhusky-harness -am test-compile exec:java \
  -Dexec.mainClass="dev.openhusky.harness.HarnessMain" \
  -Dexec.args="--port 3080 --workspace /tmp/openhusky-harness-ws"
```

Open `http://127.0.0.1:3080` in your browser.
