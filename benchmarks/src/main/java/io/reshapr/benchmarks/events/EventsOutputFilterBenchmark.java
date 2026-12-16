/*
 * Copyright The Reshapr Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.reshapr.benchmarks.events;

import io.reshapr.json.ObjectMapperFactory;
import io.reshapr.proxy.events.BrokerCapabilities;
import io.reshapr.proxy.mcp.WorkCache;
import io.reshapr.proxy.mcp.events.AsyncAPIMcpEventConverter;
import io.reshapr.proxy.mcp.events.McpEventsSchema;
import io.reshapr.proxy.mcp.filters.ToolsOutputFiltersApplier;
import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;
import io.reshapr.proxy.registry.ConfigurationEntry;
import io.reshapr.proxy.registry.ExpositionEntry;
import io.reshapr.proxy.registry.OperationEntry;
import io.reshapr.proxy.registry.ServiceEntry;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Micro-benchmark for MCP Events payload filtering and {@link ToolsOutputFiltersApplier}.
 *
 * <p>Uses the AsyncAPI and ToolsOutputFilters fixtures bundled under {@code src/main/resources/events/}
 * together with deterministic payloads from {@link EventsBenchPayloads}.</p>
 *
 * <p>Axes:</p>
 * <ul>
 *   <li>{@code payloadSize}: {@code SMALL} (~600 B) / {@code MEDIUM} (~4 KiB) / {@code LARGE} (~15 KiB)</li>
 *   <li>{@code filterMode}: {@code RETAIN_ONLY} / {@code RETAIN_COMPACT} / {@code RETAIN_PATCH_COMPACT} / {@code TOON}</li>
 *   <li>Cache lifecycle: {@code warmCache}, {@code warmCacheFreshConverter} (as in {@code events/poll}), and {@code coldCache}</li>
 * </ul>
 *
 * <p>Run with {@code -prof gc} to capture latency ({@code us/op}) and heap allocations ({@code B/op}).</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 1, jvmArgsAppend = { "--enable-preview", "-Xms1g", "-Xmx1g" })
public class EventsOutputFilterBenchmark {

   @State(Scope.Benchmark)
   public static class BenchState {

      @Param({ "SMALL", "MEDIUM", "LARGE" })
      public String payloadSize;

      @Param({ "RETAIN_ONLY", "RETAIN_COMPACT", "RETAIN_PATCH_COMPACT", "TOON" })
      public String filterMode;

      ObjectMapper jsonMapper;
      WorkCache warmCache;
      BrokerCapabilities capabilities;
      ExpositionEntry filteredExpo;
      LegacyToolsOutputFiltersApplier legacyApplier;
      ToolsOutputFiltersApplier optimizedApplier;
      AsyncAPIMcpEventConverter filteredConverter;
      AsyncAPIMcpEventConverter unfilteredConverter;
      String payload;

      @Setup(Level.Trial)
      public void setup() throws Exception {
         jsonMapper = ObjectMapperFactory.getJsonObjectMapper();
         ObjectMapper yamlMapper = ObjectMapperFactory.getYamlObjectMapper();
         warmCache = new WorkCache(100);
         capabilities = new BrokerCapabilities(true, true, true, false);

         String asyncSpec = EventsBenchPayloads.loadResource(EventsBenchPayloads.ASYNC_SPEC_RESOURCE);
         String filtersYaml = EventsBenchPayloads.loadResource(EventsBenchPayloads.FILTERS_RESOURCE);

         ServiceEntry service = new ServiceEntry("svc-bench", "acme", "Orders", "1.0.0", "ASYNC",
               List.of(new OperationEntry("onOrderCreated", "SEND", "orders.created", "OrderCreated", "OrderCreated")));
         ConfigurationEntry config = new ConfigurationEntry("cfg-bench", "cfg", "kafka://broker:9092",
               null, List.of(), List.of(), null, null, null);
         ArtifactEntry mainArtifact = new ArtifactEntry("art-async", "orders.yaml", "orders.yaml",
               ArtifactEntryType.ASYNC_API_SPEC, true, asyncSpec);
         ArtifactEntry filterArtifact = new ArtifactEntry("art-tof", "filters.yaml", null,
               ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS, false, filtersYaml);
         List<ArtifactEntry> filterArtifacts = List.of(filterArtifact);

         filteredExpo = new ExpositionEntry("expo-filtered", "orders", service, config, mainArtifact, filterArtifacts);
         ExpositionEntry unfilteredExpo = new ExpositionEntry("expo-unfiltered", "orders", service, config,
               mainArtifact, List.of());

         legacyApplier = new LegacyToolsOutputFiltersApplier(jsonMapper, yamlMapper, filterArtifacts, filtersYaml);
         optimizedApplier = new ToolsOutputFiltersApplier(service, filterArtifacts, warmCache);
         filteredConverter = new AsyncAPIMcpEventConverter(filteredExpo, warmCache, jsonMapper, capabilities, true);
         unfilteredConverter = new AsyncAPIMcpEventConverter(unfilteredExpo, warmCache, jsonMapper, capabilities, true);

         payload = EventsBenchPayloads.PayloadSize.valueOf(payloadSize).buildJson(jsonMapper);

         // Warm up WorkCache before measurement iterations.
         optimizedApplier.applyFilter(filterMode, payload);
         filteredConverter.toOccurrence(filterMode, "evt-0", 1700000000000L, payload, "c0");
      }
   }

   /** Baseline: pre-optimization ToolsOutputFiltersApplier.applyFilter (string in -> string out). */
   @Benchmark
   public String applyFilter_legacy(BenchState s) throws Exception {
      return s.legacyApplier.applyFilter(s.filterMode, s.payload);
   }

   /** Optimized: compiled/streaming ToolsOutputFiltersApplier.applyFilter (string in -> string out). */
   @Benchmark
   public String applyFilter_optimized(BenchState s) {
      return s.optimizedApplier.applyFilter(s.filterMode, s.payload);
   }

   /** Baseline: naive event filtering via legacy string filter followed by re-parsing into EventOccurrence. */
   @Benchmark
   public McpEventsSchema.EventOccurrence eventOccurrence_legacy(BenchState s) throws Exception {
      String filtered = s.legacyApplier.applyFilter(s.filterMode, s.payload);
      Object data = "TOON".equals(s.filterMode) ? filtered : s.jsonMapper.readTree(filtered);
      return new McpEventsSchema.EventOccurrence("evt-1", s.filterMode,
            Instant.ofEpochMilli(1700000000000L).toString(), data, "c1");
   }

   /** Optimized warm-cache path with reused converter (as in events/stream and webhook subscriptions). */
   @Benchmark
   public McpEventsSchema.EventOccurrence eventOccurrence_warmCache(BenchState s) {
      return s.filteredConverter.toOccurrence(s.filterMode, "evt-1", 1700000000000L, s.payload, "c1");
   }

   /** Warm WorkCache with a fresh converter per call (matches McpEventsHandler.poll() in production). */
   @Benchmark
   public McpEventsSchema.EventOccurrence eventOccurrence_warmCacheFreshConverter(BenchState s) {
      AsyncAPIMcpEventConverter fresh = new AsyncAPIMcpEventConverter(s.filteredExpo, s.warmCache, s.jsonMapper,
            s.capabilities, true);
      return fresh.toOccurrence(s.filterMode, "evt-1", 1700000000000L, s.payload, "c1");
   }

   /** Cold cache: measures YAML parsing + filter trie compilation + first event filtering. */
   @Benchmark
   public McpEventsSchema.EventOccurrence eventOccurrence_coldCache(BenchState s) {
      WorkCache emptyCache = new WorkCache(10);
      AsyncAPIMcpEventConverter fresh = new AsyncAPIMcpEventConverter(s.filteredExpo, emptyCache, s.jsonMapper,
            s.capabilities, true);
      return fresh.toOccurrence(s.filterMode, "evt-1", 1700000000000L, s.payload, "c1");
   }

   /** Reference: AsyncAPIMcpEventConverter.toOccurrence without any attached output filter. */
   @Benchmark
   public McpEventsSchema.EventOccurrence eventOccurrence_unfiltered(BenchState s) {
      return s.unfilteredConverter.toOccurrence(s.filterMode, "evt-1", 1700000000000L, s.payload, "c1");
   }
}
