//> using scala 3.9.0
//> using dep ba.sake::tupson:0.32.1
//> using dep com.lihaoyi::os-lib:0.11.10

// Microbenchmark helpers (SMH via deder-microbench). Run from the repository root:
//
//   scala-cli scripts/bench.scala -- compare <base-ref> [--platform jvm|native] [benchmark args...]
//     Benchmarks <base-ref> (in a temporary git worktree) and then the current
//     working tree, one after the other on this machine, and prints the diff.
//     The platform defaults to jvm. Benchmark args default to every benchmark.
//
//   scala-cli scripts/bench.scala -- run <platform> OUT.json [benchmark args...]
//     Benchmarks the working tree and writes stripped results to OUT.json.
//
//   scala-cli scripts/bench.scala -- diff BASE.json HEAD.json
//     Diffs two result files written with `-rf json` (raw or stripped).
//
//   scala-cli scripts/bench.scala -- strip RAW.json OUT.json
//     Keeps only the fields `diff` needs plus the platform and runtime version. Raw results
//     record local paths (the JVM binary), so commit only stripped files.
//
//   scala-cli scripts/bench.scala -- table JVM.json NATIVE.json
//     Prints a Markdown table of both platforms side by side, for the README.
//
// Time is only comparable between runs on the same machine, platform runtime and settings.

import ba.sake.tupson.{*, given}

case class Metric(score: Double, scoreError: Double | String, scoreUnit: String) derives JsonRW

case class Result(
    benchmark: String,
    jmhVersion: String = "",
    jdkVersion: String = "",
    vmVersion: String = "",
    forks: Int = 0,
    warmupIterations: Int = 0,
    measurementIterations: Int = 0,
    params: Map[String, String] = Map.empty,
    primaryMetric: Metric
) derives JsonRW

val platforms = Set("jvm", "native")
val packagePrefix = "ba.sake.potateh."

def strip(in: os.Path, out: os.Path): Unit = {
  val results = os.read(in).parseJson[List[Result]]
  val json = results.toJson(spaces = 2)
  if json.contains(os.home.toString) then sys.error(s"Stripped output still contains ${os.home}")
  os.write.over(out, json + "\n", createFolders = true)
  println(s"Wrote ${results.size} results to $out")
}

case class Row(score: Double, error: Double, unit: String)

def load(path: os.Path): Map[(String, String), Row] = {
  os.read(path)
    .parseJson[List[Result]]
    .map { r =>
      val name = r.benchmark.stripPrefix(packagePrefix)
      val params = r.params.toList.sorted.map((k, v) => s"$k=$v").mkString(",")
      val error = r.primaryMetric.scoreError match
        case d: Double => if d.isNaN then 0.0 else d
        case _         => 0.0 // written as "NaN" when there are too few samples
      (name, params) -> Row(r.primaryMetric.score, error, r.primaryMetric.scoreUnit)
    }
    .toMap
}

def pct(head: Double, base: Double): Double = if base == 0 then 0 else (head - base) / base * 100

// Flag a row when time moves more than 5% with non-overlapping error intervals.
def diff(basePath: os.Path, headPath: os.Path): Unit = {
  val base = load(basePath)
  val head = load(headPath)
  val keys = (base.keySet intersect head.keySet).toList.sorted
  val nameW = keys.map(_._1.length).maxOption.getOrElse(9) max 9
  val paramsW = keys.map(_._2.length).maxOption.getOrElse(6) max 6
  def cols(name: String, params: String) = name.padTo(nameW, ' ') + " " + params.padTo(paramsW, ' ')
  println(cols("benchmark", "params") + f" ${"base"}%10s ${"head"}%10s ${"Δtime"}%7s")
  var flagged = 0
  for key <- keys do {
    val b = base(key)
    val h = head(key)
    val dt = pct(h.score, b.score)
    val moved = math.abs(dt) > 5 && (h.score - h.error > b.score + b.error || h.score + h.error < b.score - b.error)
    val mark = if moved then " !" else ""
    if moved then flagged += 1
    println(cols(key._1, key._2) + f" ${b.score}%10.3f ${h.score}%10.3f $dt%+6.1f%%$mark")
  }
  for
    (side, missing) <- List("base" -> (head.keySet -- base.keySet), "head" -> (base.keySet -- head.keySet))
    key <- missing.toList.sorted
  do println(s"(missing in $side) ${key._1} ${key._2}")
  val unit = base.values.headOption.fold("")(_.unit)
  println(s"\nTime unit: $unit. $flagged of ${keys.size} rows flagged (!).")
}

def fmt(row: Row): String = {
  val digits = if row.score >= 100 then 0 else if row.score >= 10 then 1 else 2
  val score = BigDecimal(row.score).setScale(digits, BigDecimal.RoundingMode.HALF_UP).toString
  val error = BigDecimal(row.error).setScale(digits, BigDecimal.RoundingMode.HALF_UP).toString
  s"$score ± $error"
}

def table(jvmPath: os.Path, nativePath: os.Path): Unit = {
  val jvm = load(jvmPath)
  val native = load(nativePath)
  val keys = (jvm.keySet ++ native.keySet).toList.sorted
  val unit = (jvm.values ++ native.values).headOption.fold("")(_.unit)
  println(s"| Benchmark | Params | JVM ($unit) | Native ($unit) | Native / JVM |")
  println("| --- | --- | ---: | ---: | ---: |")
  for key <- keys do {
    val j = jvm.get(key)
    val n = native.get(key)
    val ratio = (for
      a <- j
      b <- n if a.score > 0
    yield f"${b.score / a.score}%.1f×").getOrElse("—")
    println(s"| `${key._1}` | ${key._2.replace("=", " = ")} | ${j.fold("—")(fmt)} | ${n.fold("—")(fmt)} | $ratio |")
  }
}

def run(dir: os.Path, platform: String, results: os.Path, benchArgs: Seq[String]): Unit = {
  println(s"==> Benchmarking $dir on $platform")
  // A stale file from an earlier run would otherwise pass for this run's results.
  os.remove(results)
  os.proc(
    "deder",
    "exec",
    "-m",
    s"benchmarks-$platform",
    "-t",
    "microbenchRun",
    "--",
    "-rf",
    "json",
    "-rff",
    results.toString,
    benchArgs
  ).call(cwd = dir, stdout = os.Inherit, stderr = os.Inherit)
  // An empty result file is left behind when every fork fails.
  if !os.exists(results) || os.size(results) < 16 then sys.error(s"No benchmark results in $results")
}

def parsePlatform(p: String): String = {
  if !platforms(p) then sys.error(s"Unknown platform '$p', expected one of ${platforms.mkString(", ")}")
  p
}

def defaultArgs(args: Seq[String]): Seq[String] = if args.isEmpty then Seq(packagePrefix) else args

def compare(baseRef: String, args: Seq[String]): Unit = {
  val (platform, rest) = args match
    case "--platform" +: p +: tail => (parsePlatform(p), tail)
    case other                     => ("jvm", other)
  val benchArgs = defaultArgs(rest)
  val repo = os.pwd
  val sha = os.proc("git", "rev-parse", "--short", baseRef).call(cwd = repo).out.trim()
  val work = repo / ".worktrees" / "bench"
  val baseDir = work / s"base-$sha"
  val baseResults = work / s"base-$sha-$platform.json"
  val headResults = work / s"head-$platform.json"
  os.makeDir.all(work)
  if os.exists(baseDir) then os.proc("git", "worktree", "remove", "--force", baseDir).call(cwd = repo)
  os.proc("git", "worktree", "add", "--detach", baseDir, sha).call(cwd = repo, stdout = os.Inherit)
  try run(baseDir, platform, baseResults, benchArgs)
  finally os.proc("git", "worktree", "remove", "--force", baseDir).call(cwd = repo)
  run(repo, platform, headResults, benchArgs)
  println(s"\nBase $sha vs working tree on $platform (results in $work):\n")
  diff(baseResults, headResults)
}

def runOne(platform: String, out: os.Path, args: Seq[String]): Unit = {
  val raw = os.pwd / ".worktrees" / "bench" / s"raw-$platform.json"
  os.makeDir.all(raw / os.up)
  run(os.pwd, platform, raw, defaultArgs(args))
  strip(raw, out)
}

@main def bench(args: String*): Unit = args.toList match
  case "diff" :: base :: head :: Nil    => diff(os.Path(base, os.pwd), os.Path(head, os.pwd))
  case "strip" :: in :: out :: Nil      => strip(os.Path(in, os.pwd), os.Path(out, os.pwd))
  case "table" :: jvm :: native :: Nil  => table(os.Path(jvm, os.pwd), os.Path(native, os.pwd))
  case "run" :: platform :: out :: rest => runOne(parsePlatform(platform), os.Path(out, os.pwd), rest)
  case "compare" :: baseRef :: rest     => compare(baseRef, rest)
  case _                                =>
    System.err.println(
      "usage: bench.scala -- compare <base-ref> [--platform jvm|native] [benchmark args...]" +
        " | run jvm|native OUT.json [benchmark args...] | diff BASE.json HEAD.json | strip RAW.json OUT.json" +
        " | table JVM.json NATIVE.json"
    )
    sys.exit(2)
