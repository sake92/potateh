# JMH benchmarks

JVM microbenchmarks for hot paths in the core. Inputs and outputs are in memory
unless noted, so they measure Potateh's CPU and allocation cost, not socket I/O.
For end-to-end throughput, use the [HTTP benchmark](../http/README.md).

| Benchmark | Measures |
| --- | --- |
| `RequestHeadParseBenchmark` | Request-head parsing through `ConnectionInput` with pipelined heads, for a minimal and a realistic browser request; `parseAndTarget` also builds the `Request` and reads its raw path and query. |
| `ResponseHeadPrepareBenchmark` | Response-head validation and serialization, with headers supplied, built with `Headers.from` or `Headers.unchecked`, and with a small body as bytes or a writer. |
| `HeaderBenchmark` | Case-insensitive lookup and list parsing for absent, single and repeated fields. |
| `KeepAliveReadTimeoutBenchmark` | The read-timeout work of one keep-alive request: idle peek, head deadline, head parsing and, for `post`, the body timeout and a two-byte body read. Timeouts go to a real loopback socket, so this includes `Socket.setSoTimeout`. `ReadTimeoutTest` asserts the matching call count. |
| `BodyTransferBenchmark` | `transferTo` of a Content-Length body of 2 B, 16 KiB and 1 MiB through `ConnectionInput`'s 8 KiB buffer. |

From the repository root, list the benchmarks, then run one with the GC profiler
to measure time and bytes allocated per operation:

```sh
deder exec -m jmh-benchmarks -t jmhList
deder exec -m jmh-benchmarks -t jmhRun -- -bm avgt -tu ns -wi 3 -i 5 -w 1s -r 1s -f 2 -prof gc '.*HeaderBenchmark.*'
```

Replace the pattern to select other benchmarks. Fixture construction happens
before measurement. Compare before-and-after results with the same JDK on the
same machine.
