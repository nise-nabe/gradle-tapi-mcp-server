#!/usr/bin/env python3
"""Measure dependency-sources inverted-index build, size, and search latency."""

from __future__ import annotations

import argparse
import json
import os
import platform
import queue
import re
import statistics
import subprocess
import threading
import time
import zipfile
from pathlib import Path

PROJECT_DIR = Path(__file__).resolve().parents[1]
DEFAULT_REPOSITORY = "https://repo1.maven.org/maven2"
DEFAULT_ARTIFACTS = [
    ("org.springframework.boot", "spring-boot-autoconfigure", "3.3.0"),
    ("org.springframework", "spring-core", "6.1.8"),
    ("com.google.guava", "guava", "33.2.1-jre"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "2.0.0"),
]
DEFAULT_QUERIES = ["AutoConfiguration", "Assert", "ImmutableList", "StringUtils", "NotExistZzz"]
SOURCE_EXTENSIONS = {"java", "kt", "kts"}


def resolve_jar() -> Path:
    libs_dir = PROJECT_DIR / "build/libs"
    jars = [
        path
        for path in libs_dir.glob("gradle-tapi-mcp-server-*.jar")
        if not path.name.endswith("-plain.jar")
    ]
    if not jars:
        raise FileNotFoundError(f"No fat jar found in {libs_dir}; run ./gradlew jar first")
    return max(jars, key=lambda path: path.stat().st_mtime)


class McpClient:
    def __init__(self, jar: Path, project_dir: Path):
        self.proc = subprocess.Popen(
            ["java", "-jar", str(jar)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            env={**os.environ, "GRADLE_PROJECT_DIR": str(project_dir)},
            text=True,
            bufsize=1,
        )
        assert self.proc.stdin and self.proc.stdout
        self.next_id = 1
        self.lines: queue.Queue[str] = queue.Queue()
        self.reader = threading.Thread(target=self._read_stdout, daemon=True)
        self.reader.start()

    def _read_stdout(self) -> None:
        assert self.proc.stdout
        for line in self.proc.stdout:
            self.lines.put(line)

    def close(self) -> None:
        self.proc.kill()
        try:
            self.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.proc.kill()

    def __enter__(self) -> "McpClient":
        self.initialize()
        return self

    def __exit__(self, *_: object) -> None:
        self.close()

    def _send(self, payload: dict) -> None:
        assert self.proc.stdin
        self.proc.stdin.write(json.dumps(payload, separators=(",", ":")) + "\n")
        self.proc.stdin.flush()

    def _read_response(self, request_id: int, timeout: float) -> dict:
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(f"timed out waiting for MCP response id {request_id}")
            try:
                line = self.lines.get(timeout=remaining)
            except queue.Empty as error:
                raise TimeoutError(f"timed out waiting for MCP response id {request_id}") from error
            message = json.loads(line)
            if message.get("id") == request_id:
                return message

    def initialize(self) -> None:
        request_id = self.next_id
        self.next_id += 1
        self._send(
            {
                "jsonrpc": "2.0",
                "id": request_id,
                "method": "initialize",
                "params": {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": {"name": "dependency-index-benchmark", "version": "1.0"},
                },
            }
        )
        self._read_response(request_id, timeout=30)
        self._send({"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}})

    def call(self, tool: str, arguments: dict, timeout: float = 120) -> dict:
        request_id = self.next_id
        self.next_id += 1
        self._send(
            {
                "jsonrpc": "2.0",
                "id": request_id,
                "method": "tools/call",
                "params": {"name": tool, "arguments": arguments},
            }
        )
        response = self._read_response(request_id, timeout=timeout)
        result = response.get("result", {})
        text = result.get("content", [{}])[0].get("text", "{}")
        payload = json.loads(text)
        if result.get("isError"):
            raise RuntimeError(f"{tool} failed: {payload}")
        if isinstance(payload, dict) and "error" in payload:
            raise RuntimeError(f"{tool} failed: {payload['error']}")
        return payload

    def connect(self, project_dir: Path) -> None:
        self.call("gradle_connect", {"projectDirectory": str(project_dir)})

    def index_and_wait(self, arguments: dict, timeout: float = 180) -> dict:
        result = self.call("gradle_index_dependency_sources", arguments, timeout=timeout)
        while result.get("status") in {"queued", "running"}:
            time.sleep(0.05)
            result = self.call(
                "gradle_get_dependency_sources_index_status",
                {"indexId": result["indexId"]},
                timeout=30,
            )
        if result.get("status") != "succeeded":
            raise RuntimeError(f"indexing did not succeed: {result}")
        return result


def artifact_args() -> list[dict[str, str]]:
    return [
        {"group": group, "name": name, "version": version}
        for group, name, version in DEFAULT_ARTIFACTS
    ]


def index_arguments(
    project_dir: Path,
    mode: str,
    force: bool,
    repository: str,
    download: bool = False,
) -> dict:
    return {
        "projectDirectory": str(project_dir),
        "tokenMode": mode,
        "artifacts": artifact_args(),
        "sourcesRepositories": [repository],
        "downloadSources": download,
        "forceReindex": force,
    }


def index_dir(project_dir: Path, mode: str) -> Path:
    return project_dir / ".gradle/mcp-dependency-sources" / mode


def directory_file_sizes(path: Path) -> dict[str, int]:
    return {file.name: file.stat().st_size for file in sorted(path.iterdir()) if file.is_file()}


def source_jars(project_dir: Path) -> list[Path]:
    base = project_dir / ".gradle/mcp-dependency-sources/jars"
    return [
        base
        / group.replace(".", "/")
        / name
        / version
        / f"{name}-{version}-sources.jar"
        for group, name, version in DEFAULT_ARTIFACTS
    ]


def corpus_stats(jars: list[Path]) -> dict:
    documents = 0
    compressed = 0
    uncompressed = 0
    for jar in jars:
        with zipfile.ZipFile(jar) as archive:
            for info in archive.infolist():
                extension = info.filename.rsplit(".", 1)[-1].lower() if "." in info.filename else ""
                if info.is_dir() or extension not in SOURCE_EXTENSIONS:
                    continue
                documents += 1
                compressed += info.compress_size
                uncompressed += info.file_size
    return {
        "artifacts": [f"{group}:{name}:{version}" for group, name, version in DEFAULT_ARTIFACTS],
        "jarCount": len(jars),
        "sourceDocumentCount": documents,
        "compressedSourceBytes": compressed,
        "uncompressedSourceBytes": uncompressed,
    }


def scan_corpus_once(jars: list[Path], query: str) -> int:
    pattern = re.compile(r"(?<![A-Za-z0-9_$])" + re.escape(query) + r"(?![A-Za-z0-9_$])")
    count = 0
    for jar in jars:
        with zipfile.ZipFile(jar) as archive:
            for info in archive.infolist():
                extension = info.filename.rsplit(".", 1)[-1].lower() if "." in info.filename else ""
                if info.is_dir() or extension not in SOURCE_EXTENSIONS:
                    continue
                text = archive.read(info).decode("utf-8")
                count += len(pattern.findall(text))
    return count


def summarize(samples: list[float]) -> dict:
    return {
        "samples": [round(sample, 3) for sample in samples],
        "median": round(statistics.median(samples), 3),
        "min": round(min(samples), 3),
        "max": round(max(samples), 3),
    }


def measure_index_builds(
    jar: Path,
    project_dir: Path,
    mode: str,
    runs: int,
    repository: str,
) -> tuple[dict, dict]:
    samples: list[float] = []
    cache_samples: list[float] = []
    stats: dict = {}
    for _ in range(runs):
        with McpClient(jar, project_dir) as client:
            client.connect(project_dir)
            start = time.perf_counter()
            stats = client.index_and_wait(index_arguments(project_dir, mode, force=True, repository=repository))
            samples.append((time.perf_counter() - start) * 1000)

            start = time.perf_counter()
            cached = client.index_and_wait(index_arguments(project_dir, mode, force=False, repository=repository))
            cache_samples.append((time.perf_counter() - start) * 1000)
            if not cached.get("cacheHit"):
                raise RuntimeError("expected the second index call to be a cache hit")
    return (
        {
            "buildMs": summarize(samples),
            "cacheHitMs": summarize(cache_samples),
            "docCount": stats.get("docCount"),
            "nameCount": stats.get("nameCount"),
            "occurrenceCount": stats.get("occurrenceCount"),
            "memberCount": stats.get("memberCount"),
            "fileBytes": directory_file_sizes(index_dir(project_dir, mode)),
        },
        stats,
    )


def measure_searches(jar: Path, project_dir: Path, mode: str, cold_runs: int, warm_runs: int) -> dict:
    cold_samples: list[float] = []
    warm_by_query: dict[str, list[float]] = {query: [] for query in DEFAULT_QUERIES}
    hit_counts: dict[str, int] = {}
    truncated: dict[str, bool] = {}
    for _ in range(cold_runs):
        with McpClient(jar, project_dir) as client:
            client.connect(project_dir)
            start = time.perf_counter()
            first = client.call(
                "gradle_search_dependency_sources",
                {
                    "projectDirectory": str(project_dir),
                    "query": DEFAULT_QUERIES[0],
                    "tokenMode": mode,
                    "limit": 100,
                },
            )
            cold_samples.append((time.perf_counter() - start) * 1000)
            hit_counts[DEFAULT_QUERIES[0]] = first.get("hitCount", 0)
            truncated[DEFAULT_QUERIES[0]] = bool(first.get("hitsTruncated"))
            for query in DEFAULT_QUERIES:
                for _ in range(warm_runs):
                    start = time.perf_counter()
                    result = client.call(
                        "gradle_search_dependency_sources",
                        {
                            "projectDirectory": str(project_dir),
                            "query": query,
                            "tokenMode": mode,
                            "limit": 100,
                        },
                    )
                    warm_by_query[query].append((time.perf_counter() - start) * 1000)
                    hit_counts[query] = result.get("hitCount", 0)
                    truncated[query] = bool(result.get("hitsTruncated"))
    return {
        "coldFirstSearchMs": summarize(cold_samples),
        "coldFirstQuery": DEFAULT_QUERIES[0],
        "warmSearchMs": {query: summarize(samples) for query, samples in warm_by_query.items()},
        "returnedHitCountAtLimit100": hit_counts,
        "hitsTruncatedAtLimit100": truncated,
        "limit": 100,
    }


def measure_naive_scan(jars: list[Path], runs: int) -> dict:
    measurements = {}
    for query in DEFAULT_QUERIES:
        samples = []
        occurrences = 0
        for _ in range(runs):
            start = time.perf_counter()
            occurrences = scan_corpus_once(jars, query)
            samples.append((time.perf_counter() - start) * 1000)
        measurements[query] = {**summarize(samples), "occurrences": occurrences}
    return measurements


def java_version() -> str:
    proc = subprocess.run(
        ["java", "-version"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=False,
    )
    lines = (proc.stderr or proc.stdout).splitlines()
    version_line = next(
        (line for line in lines if "openjdk version" in line or "java version" in line),
        lines[0] if lines else "unknown",
    )
    return version_line.strip()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runs", type=int, default=3, help="index build repetitions per token mode")
    parser.add_argument("--cold-runs", type=int, default=3, help="fresh-server first-search repetitions")
    parser.add_argument("--warm-runs", type=int, default=20, help="in-process repetitions per query")
    parser.add_argument("--scan-runs", type=int, default=5, help="naive zip scan repetitions")
    parser.add_argument("--output", type=Path, help="write JSON measurement to this path")
    parser.add_argument(
        "--sources-repository",
        default=DEFAULT_REPOSITORY,
        help="Maven-layout repository used only to prime missing sources jars",
    )
    args = parser.parse_args()

    jar = resolve_jar()
    project_dir = PROJECT_DIR

    with McpClient(jar, project_dir) as client:
        client.connect(project_dir)
        client.index_and_wait(
            index_arguments(
                project_dir,
                "idents",
                force=False,
                repository=args.sources_repository,
                download=True,
            )
        )

    jars = source_jars(project_dir)
    missing = [str(path) for path in jars if not path.is_file()]
    if missing:
        raise RuntimeError(f"missing primed source jars: {missing}")

    result = {
        "benchmark": {
            "artifactSet": "four diverse Maven dependency source jars",
            "queries": DEFAULT_QUERIES,
            "runs": args.runs,
            "coldRuns": args.cold_runs,
            "warmRuns": args.warm_runs,
            "scanRuns": args.scan_runs,
            "indexBuildIncludesNetworkDownload": False,
            "searchLimit": 100,
        },
        "environment": {
            "os": platform.platform(),
            "python": platform.python_version(),
            "java": java_version(),
            "cpuCount": os.cpu_count(),
        },
        "corpus": corpus_stats(jars),
        "modes": {},
        "naiveZipScanMs": {},
    }

    for mode in ("all", "idents"):
        mode_result, _ = measure_index_builds(
            jar,
            project_dir,
            mode,
            args.runs,
            args.sources_repository,
        )
        mode_result["search"] = measure_searches(
            jar,
            project_dir,
            mode,
            cold_runs=args.cold_runs,
            warm_runs=args.warm_runs,
        )
        mode_result["totalIndexBytes"] = sum(mode_result["fileBytes"].values())
        result["modes"][mode] = mode_result

    result["naiveZipScanMs"] = measure_naive_scan(jars, args.scan_runs)

    output = json.dumps(result, indent=2, sort_keys=True)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output + "\n", encoding="utf-8")
    print(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
