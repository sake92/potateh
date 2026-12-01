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
deder exec -m benchmarks-jvm -t microbenchRun -- -bm avgt -tu ns -wi 3 -i 5 -w 1s -r 1s -f 2 'HeaderBenchmark'
deder exec -m benchmarks-native -t microbenchRun -- -bm avgt -tu ns -wi 3 -i 5 -w 1s -r 1s -f 2 'HeaderBenchmark'
```

Arguments after `--` are JMH options on both platforms, including
`-rf json -rff results.json`. Replace the pattern to select other benchmarks.
SMH has no profilers (`-prof`), so there are no allocation numbers yet.

Every source must compile on both platforms. SMH needs benchmark classes to be
top-level and not `private`, and benchmark methods to return a concrete type
(`AnyRef`, not `Any`).

Fixture construction happens before measurement. Compare before-and-after
results on the same platform, JDK or Scala Native version, and machine.
