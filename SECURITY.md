# Security Policy

## Supported Versions

| Version | Supported |
| --- | --- |
| `0.5.x` | Yes |
| `0.4.x` | Security fixes only |
| `< 0.4.0` | No (please upgrade to `0.5.0`) |

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, report them privately via:
- **GitHub Private Vulnerability Reporting** (Security tab → *Report a vulnerability* on `openhusky-ai/openhusky`), or
- **Email**: `handlecoding@gmail.com` with subject `[SECURITY] OpenHusky: <short summary>`.

Please include:
- Affected module(s) and version (`dev.openhusky:*`)
- Minimal reproduction steps or proof-of-concept
- Potential impact (e.g., sandbox escape, cross-tenant session access, permission policy bypass, prompt/header injection)

We aim to acknowledge reports within **48 hours** and coordinate a fix and advisory before public disclosure.

## Security Design Baseline

OpenHusky is designed to be **fail-closed by default**:
- `PermissionPolicy.failClosed()` denies all tools unless explicitly allowed or approved.
- `SessionAccessPolicy.TENANT_ISOLATED` enforces tenant isolation by default across shared `SessionStore` instances.
- `LocalOsSandbox` fails closed when OS isolation binaries (`bwrap` / `sandbox-exec`) are unavailable.
- `AgUiJdkHttpHandler` enforces bounded HTTP body reads and supports pre-stream `401`/`403` authentication via `AgUiHttpPrincipalResolver`.
