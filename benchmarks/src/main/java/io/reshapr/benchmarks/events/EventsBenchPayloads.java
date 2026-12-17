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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Deterministic payload and fixture loader for {@link EventsOutputFilterBenchmark}.
 * Everything is built once during trial setup so the benchmark loop only measures filtering work.
 * @author vaishnav
 */
public final class EventsBenchPayloads {

   public static final String ASYNC_SPEC_RESOURCE = "/events/orders-asyncapi.yaml";
   public static final String TOOLS_FILTERS_RESOURCE = "/events/orders-output-filters.yaml";
   public static final String EVENTS_FILTERS_RESOURCE = "/events/orders-events-filters.yaml";

   /** Event payload size presets: ~600 B / ~4 KiB / ~15 KiB of JSON. */
   public enum PayloadSize {
      SMALL(3),
      MEDIUM(15),
      LARGE(50);

      private final int items;

      PayloadSize(int items) {
         this.items = items;
      }

      /** Build a deterministic order-event JSON payload of the target size. */
      public String buildJson(ObjectMapper mapper) throws IOException {
         return EventsBenchPayloads.buildOrderEventJson(mapper, items);
      }
   }

   private EventsBenchPayloads() {
   }

   /** Load a UTF-8 classpath resource bundled in {@code src/main/resources}. */
   public static String loadResource(String resourcePath) throws IOException {
      try (InputStream is = EventsBenchPayloads.class.getResourceAsStream(resourcePath)) {
         if (is == null) {
            throw new IOException("Benchmark resource not found on classpath: " + resourcePath);
         }
         return new String(is.readAllBytes(), StandardCharsets.UTF_8);
      }
   }

   /** Build a deterministic order-event JSON document with nested objects, sparse fields, and {@code itemCount} items. */
   public static String buildOrderEventJson(ObjectMapper mapper, int itemCount) throws IOException {
      ObjectNode root = mapper.createObjectNode();
      root.put("orderId", "ord-2026-000142");
      root.put("org", "acme");
      root.put("internalAuditHash", "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08");
      root.putNull("deletedAt");
      root.put("emptyNote", "");

      ObjectNode customer = root.putObject("customer");
      customer.put("name", "Alice Example");
      customer.put("email", "alice@example.com");
      customer.put("loyaltyNumber", "LOY-998877");
      customer.put("internalRiskScore", 0.02);
      customer.putNull("secondaryPhone");

      ObjectNode metadata = root.putObject("metadata");
      metadata.put("region", "eu-west-1");
      metadata.put("source", "checkout-v3");
      metadata.put("traceId", "4bf92f3577b34da6a3ce929d0e0e4736");
      metadata.put("emptyTag", "");

      ArrayNode items = root.putArray("items");
      for (int i = 0; i < itemCount; i++) {
         ObjectNode item = items.addObject();
         item.put("name", "Product Item #" + i);
         item.put("sku", "SKU-000" + i);
         item.put("warehouseLocation", "AISLE-" + (i % 12) + "-BIN-" + i);
         item.put("unitCostCents", 1299 + i);
         item.put("supplierSecretCode", "SUP-" + i + "-XYZ");
         item.put("description", "Verbose internal catalog description for item " + i
               + " with extra telemetry fields that should not reach the LLM context window.");
         item.putNull("discountCode");
      }
      return mapper.writeValueAsString(root);
   }
}

