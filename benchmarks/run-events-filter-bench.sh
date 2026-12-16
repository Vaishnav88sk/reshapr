#!/usr/bin/env bash
# Pre-requisites:
# - install proxy module: ./mvnw install -DskipTests -pl proxy -am
# - package the benchmark jar: cd benchmarks && ./mvnw clean package
# - install jq

set -euo pipefail

# Run the benchmark and save results to JSON
java --enable-preview -jar target/benchmarks.jar EventsOutputFilterBenchmark \
     -prof gc -rf json -rff results-events-filter.json "$@"

# Tip: limit axes with -p. Available parameters:
# - payloadSize: SMALL,MEDIUM,LARGE
# - filterMode:  RETAIN_ONLY,RETAIN_COMPACT,RETAIN_PATCH_COMPACT,TOON
# Example:
# ./run-events-filter-bench.sh -p payloadSize=LARGE -p filterMode=RETAIN_ONLY,RETAIN_COMPACT

echo ""
echo "--------------------------"
echo "Events Output Filter Benchmark Results:"
echo "--------------------------"
./summarize.sh results-events-filter.json
