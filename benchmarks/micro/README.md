# Microbenchmarks

JMH-style microbenchmarks for hot paths in the core, run on the JVM and Scala
Native from the same sources in `src/` with
[SMH](https://github.com/WojciechMazur/scala-microbench-harness) through Deder's
`microbench` plugin. Inputs and outputs are in memory unless noted, so they
measure Potateh's CPU cost, not socket I/O. For end-to-end throughput, use the
[HTTP benchmark](../http/README.md).

| Module | Platform |
| --- | --- |
| `benchmarks-jvm` | JVM |
| `benchmarks-native` | Scala Native, release build |

| Benchmark | Measures |
| --- | --- |
| `RequestHeadParseBenchmark` | Request-head parsing through `ConnectionInput` with pipelined heads, for a minimal and a realistic browser request; `parseAndTarget` also builds the `Request` and reads its raw path and query. |
| `ResponseHeadPrepareBenchmark` | Response-head validation and serialization, with headers supplied, built with `Headers.from` or `Headers.unchecked`, and with a small body as bytes or a writer. |
| `HeaderBenchmark` | Case-insensitive lookup and list parsing for absent, single and repeated fields. |
| `KeepAliveReadTimeoutBenchmark` | The read-timeout work of one keep-alive request: idle peek, head deadline, head parsing and, for `post`, the body timeout and a two-byte body read. Timeouts go to a real loopback socket, so this includes `Socket.setSoTimeout`. `ReadTimeoutTest` asserts the matching call count. |
| `BodyTransferBenchmark` | `transferTo` of a Content-Length body of 2 B, 16 KiB and 1 MiB through `ConnectionInput`'s 8 KiB buffer. |

From the repository root, list the benchmarks, then run some on either platform:

```sh
deder exec -m benchmarks-jvm -t microbenchList
deder exec -m benchmarks-jvm -t microbenchRun -- 'HeaderBenchmark'
deder exec -m benchmarks-native -t microbenchRun -- 'HeaderBenchmark'
```

Each benchmark defaults to average time in ns/op, 1 fork, 3×1 s warmup and
5×1 s measurement. Arguments after `--` are JMH options on both platforms and
override those, for example `-f 2 -i 10`, or `-rf json -rff results.json`. Replace the pattern to select other benchmarks.
SMH has no profilers (`-prof`), so there are no allocation numbers yet.

Every source must compile on both platforms. SMH needs benchmark classes to be
top-level and not `private`, and benchmark methods to return a concrete type
(`AnyRef`, not `Any`).

Fixture construction happens before measurement. Compare before-and-after
results on the same platform, JDK or Scala Native version, and machine.

## Checking for regressions

To check a change, benchmark it against a base commit on the same machine. The
platform defaults to `jvm`:

```sh
scala-cli scripts/bench.scala -- compare main
scala-cli scripts/bench.scala -- compare main --platform native 'HeaderBenchmark'
```

Rows that move more than 5% with non-overlapping error intervals are flagged with `!`.

## Reference results

The table holds only the latest reference run; replace it, and its files in
[`results/`](results/), rather than adding rows. To record a new one:

```sh
scala-cli scripts/bench.scala -- run jvm results/DATE-SHA-jvm.json
scala-cli scripts/bench.scala -- run native results/DATE-SHA-native.json
scala-cli scripts/bench.scala -- table results/DATE-SHA-jvm.json results/DATE-SHA-native.json
```

Run from the repository root, with paths under `benchmarks/micro/`. `run`
strips local paths from the raw results before writing them.

Run at [`7f4af60`](results/) on an Apple M1 Pro (10 cores, macOS 27.2): Temurin
21.0.13.1 and Scala Native 0.5.13 (`release-full`, full LTO, multithreaded), SMH 1.0.1,
default settings. Errors are 99.9% confidence intervals.

| Benchmark | Params | JVM (ns/op) | Native (ns/op) | Native / JVM |
| --- | --- | ---: | ---: | ---: |
| `BodyTransferBenchmark.transferTo` | size = 1048576 | 21331 ± 288 | 14926 ± 89 | 0.7× |
| `BodyTransferBenchmark.transferTo` | size = 16384 | 335 ± 21 | 256 ± 2 | 0.8× |
| `BodyTransferBenchmark.transferTo` | size = 2 | 3.38 ± 0.02 | 9.91 ± 0.17 | 2.9× |
| `HeaderBenchmark.allValues` | shape = missing | 10.3 ± 14.1 | 25.0 ± 1.5 | 2.4× |
| `HeaderBenchmark.allValues` | shape = repeated | 83.2 ± 122.5 | 139 ± 8 | 1.7× |
| `HeaderBenchmark.allValues` | shape = single | 29.1 ± 0.1 | 76.0 ± 1.6 | 2.6× |
| `HeaderBenchmark.firstValue` | shape = missing | 9.11 ± 0.08 | 22.9 ± 0.7 | 2.5× |
| `HeaderBenchmark.firstValue` | shape = repeated | 22.9 ± 0.3 | 70.1 ± 0.3 | 3.1× |
| `HeaderBenchmark.firstValue` | shape = single | 23.0 ± 0.7 | 70.0 ± 0.5 | 3.0× |
| `HeaderBenchmark.parseList` | shape = missing | 0.99 ± 2.14 | 3.04 ± 0.14 | 3.1× |
| `HeaderBenchmark.parseList` | shape = repeated | 48.8 ± 0.4 | 111 ± 5 | 2.3× |
| `HeaderBenchmark.parseList` | shape = single | 17.1 ± 0.2 | 67.8 ± 1.2 | 4.0× |
| `KeepAliveReadTimeoutBenchmark.request` | shape = get | 229 ± 26 | 536 ± 8 | 2.3× |
| `KeepAliveReadTimeoutBenchmark.request` | shape = post | 334 ± 3 | 752 ± 4 | 2.3× |
| `RequestHeadParseBenchmark.parse` | shape = arena | 243 ± 6 | 461 ± 2 | 1.9× |
| `RequestHeadParseBenchmark.parse` | shape = browser | 929 ± 18 | 2155 ± 5 | 2.3× |
| `RequestHeadParseBenchmark.parseAndTarget` | shape = arena | 267 ± 4 | 514 ± 2 | 1.9× |
| `RequestHeadParseBenchmark.parseAndTarget` | shape = browser | 720 ± 2 | 2212 ± 11 | 3.1× |
| `RequestHeadParseBenchmark.revalidate` | shape = arena | 16.3 ± 0.1 | 64.5 ± 0.4 | 4.0× |
| `RequestHeadParseBenchmark.revalidate` | shape = browser | 134 ± 1 | 873 ± 4 | 6.5× |
| `ResponseHeadPrepareBenchmark.buildAndWrite` | shape = arena_text | 103 ± 2 | 296 ± 2 | 2.9× |
| `ResponseHeadPrepareBenchmark.buildAndWrite` | shape = many_headers | 417 ± 5 | 1871 ± 9 | 4.5× |
| `ResponseHeadPrepareBenchmark.buildAndWrite` | shape = typical_json | 188 ± 4 | 814 ± 5 | 4.3× |
| `ResponseHeadPrepareBenchmark.buildUncheckedAndWrite` | shape = arena_text | 57.7 ± 0.6 | 223 ± 1 | 3.9× |
| `ResponseHeadPrepareBenchmark.buildUncheckedAndWrite` | shape = many_headers | 259 ± 1 | 1159 ± 14 | 4.5× |
| `ResponseHeadPrepareBenchmark.buildUncheckedAndWrite` | shape = typical_json | 126 ± 6 | 516 ± 6 | 4.1× |
| `ResponseHeadPrepareBenchmark.bytesResponse` | shape = arena_text | 62.2 ± 0.8 | 229 ± 2 | 3.7× |
| `ResponseHeadPrepareBenchmark.bytesResponse` | shape = many_headers | 62.1 ± 0.4 | 229 ± 2 | 3.7× |
| `ResponseHeadPrepareBenchmark.bytesResponse` | shape = typical_json | 61.7 ± 0.3 | 229 ± 1 | 3.7× |
| `ResponseHeadPrepareBenchmark.prepareAndWrite` | shape = arena_text | 53.4 ± 0.3 | 215 ± 2 | 4.0× |
| `ResponseHeadPrepareBenchmark.prepareAndWrite` | shape = many_headers | 250 ± 1 | 1142 ± 13 | 4.6× |
| `ResponseHeadPrepareBenchmark.prepareAndWrite` | shape = typical_json | 119 ± 3 | 502 ± 2 | 4.2× |
| `ResponseHeadPrepareBenchmark.writerResponse` | shape = arena_text | 64.5 ± 2.0 | 250 ± 2 | 3.9× |
| `ResponseHeadPrepareBenchmark.writerResponse` | shape = many_headers | 64.4 ± 1.3 | 251 ± 11 | 3.9× |
| `ResponseHeadPrepareBenchmark.writerResponse` | shape = typical_json | 64.7 ± 1.6 | 250 ± 4 | 3.9× |

Native is usually 2–4.5× slower than the JVM. Response-head writing and header
validation (`revalidate`) are the furthest behind, at 4–6.5×, while large body
transfers through `transferTo` are faster on Native. Three JVM rows,
`HeaderBenchmark.allValues` (`missing`, `repeated`) and `parseList` (`missing`),
were bimodal across iterations, so their errors are larger than their scores; run
them with more forks before drawing conclusions.
