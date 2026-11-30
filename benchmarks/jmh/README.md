# JMH benchmarks

From the repository root, list the JVM benchmarks or run them with the GC profiler to measure time and bytes allocated per operation:

```sh
deder exec -m header-jmh -t jmhList
deder exec -t jmhRun -m header-jmh -- -bm avgt -tu ns -wi 2 -i 3 -w 500ms -r 500ms -f 2 -prof gc '.*HeaderBenchmark.*'
```

The benchmark measures case-insensitive lookup and list parsing separately for absent, single, and repeated fields. Fixture construction happens before measurement. Use the same JDK for before-and-after comparisons.

`KeepAliveReadTimeoutBenchmark` measures the read-timeout work of one keep-alive request: the idle peek, the head deadline, head parsing and, for `post`, the body read timeout and a two-byte body read. Request bytes come from memory, and the timeouts go to a real loopback socket, so the measurement includes `Socket.setSoTimeout` and its lock. `ReadTimeoutTest` asserts the matching call count: a buffered keep-alive request sends no timeout to the socket.

```sh
deder exec -t jmhRun -m header-jmh -- -bm avgt -tu ns -wi 3 -i 5 -w 1s -r 1s -f 2 -prof gc '.*KeepAliveReadTimeoutBenchmark.*'
```

`BodyTransferBenchmark` streams a Content-Length request body of 2 B, 16 KiB and 1 MiB to an output with `transferTo`, through `ConnectionInput`'s 8 KiB buffer as on a real connection. Source and sink are in memory, so it measures Potateh's copying and allocation, not socket I/O.

```sh
deder exec -t jmhRun -m header-jmh -- -bm avgt -tu ns -wi 3 -i 5 -w 1s -r 1s -f 2 -prof gc '.*BodyTransferBenchmark.*'
```
