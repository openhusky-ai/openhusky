## Summary

<!-- Briefly describe what this PR changes and why. -->

## Related Issue / RFC

<!-- Closes #... or references docs/rfc/... -->

## Checklist

- [ ] Verified `./mvnw -B -ntp verify` passes on JDK 21+ (including ArchUnit guardrails)
- [ ] All new tests run 100% offline without external API keys or binaries (or are tagged `@Tag("live")` with `Assumptions.assumeTrue(...)`)
- [ ] No `synchronized` locks held across blocking network, subprocess, database, or file I/O
- [ ] Updated relevant docs / README / website pages if public contracts changed
