# Agent instructions

## Scala conventions

- Avoid `return`; use expressions or `scala.util.boundary` and `boundary.break` for early exits.
- In hot paths, avoid `break` across `try` blocks or nested functions: it can throw and unwind on Scala Native. Never let a broad catch intercept a `break`.
- Use named tuples for tuple data with meaningful fields, and access fields by name.
- Follow `.scalafmt.conf` for formatting and syntax rewrites.

## Validation

| Check | Command |
|---|---|
| Formatting | `scalafmt --test` |
| Compile JVM and Native | `deder exec -t compile` |
| Test JVM and Native | `deder exec -t test` |
| Binary compatibility | `deder exec -t mimaReportBinaryIssues` |

If MiMa reports a problem, prefer a compatible change. Add a `ProblemFilter` in `deder.pkl` only for a break the user approved.

## Release

`./scripts/release.sh <x.y.z>` tags a plain `x.y.z` version; the tag push triggers the publish workflow.

After a release, bump `previousVersion` in `deder.pkl`: it is the MiMa baseline.

## References

- Setup and public API: `README.md`.
- Implementation boundaries: `ARCHITECTURE.md`.
- External checks and fixtures: `conformance/README.md`.
- Benchmarks: `benchmarks/http/README.md` (end to end), `benchmarks/micro/README.md` (microbenchmarks, JVM and Native).
