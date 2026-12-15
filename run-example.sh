#!/usr/bin/env bash
# Runs the Durable Agents example: ./run-example.sh            one node
#                                       ./run-example.sh --cluster 3   three nodes, with "stop node" in the viewer
#                                       ./run-example.sh --help
set -euo pipefail
cd "$(dirname "$0")"
if [[ -z "${JAVA_HOME:-}" ]]; then
  for candidate in /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
                   /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
    if [[ -x "$candidate/bin/java" ]]; then export JAVA_HOME="$candidate"; break; fi
  done
fi
if [[ -z "${JAVA_HOME:-}" ]] && ! command -v java >/dev/null; then
  echo "Java 21 is needed. On macOS: brew install openjdk@21" >&2
  exit 1
fi
# Gradle refuses an empty --args, so pass it only when there are arguments.
if [[ $# -gt 0 ]]; then
  exec ./gradlew --quiet :durable-agents-example:run --args="$*"
else
  exec ./gradlew --quiet :durable-agents-example:run
fi
