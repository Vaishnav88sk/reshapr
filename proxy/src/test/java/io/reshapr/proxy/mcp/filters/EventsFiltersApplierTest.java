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
package io.reshapr.proxy.mcp.filters;

import io.reshapr.proxy.mcp.WorkCache;
import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;
import io.reshapr.proxy.registry.ServiceEntry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link EventsFiltersApplier}: single/batch payload filtering and JSON Schema pruning.
 * @author vaishnav
 */
class EventsFiltersApplierTest {

   private static final ObjectMapper MAPPER = new ObjectMapper();

   private static final String EVENTS_FILTERS_YAML = """
         apiVersion: reshapr.io/v1alpha1
         kind: EventsFilters
         service:
           name: Orders API
           version: '1.0.0'
         filters:
           orderCreated:
             jsonRetain:
               - /orderId
               - /customer/name
               - /items/name
             compact: true
           orderPatched:
             jsonPatches:
               - op: remove
                 path: /internalSecret
               - op: remove
                 path: /customer/ssn
           orderToon:
             jsonRetain:
               - /orderId
             convertToToon: true
           brokenFilter:
             jsonPatches:
               - op: remove
                 path: /doesNotExist
         """;

   private EventsFiltersApplier buildApplier() {
      ServiceEntry service = new ServiceEntry("svc-1", "org-1", "Orders API", "1.0.0", "ASYNC", null);
      ArtifactEntry artifact = new ArtifactEntry("art-ef-1", "events-filters.yaml", null,
            ArtifactEntryType.RESHAPR_EVENTS_FILTERS, false, EVENTS_FILTERS_YAML);
      return new EventsFiltersApplier(service, List.of(artifact), new WorkCache(100));
   }

   @Test
   void testApplyFilterSinglePayloadToonAndFallback() {
      EventsFiltersApplier applier = buildApplier();
      assertTrue(applier.hasFilters());

      String payload = """
            {
              "orderId": "ord-42",
              "secretToken": "do-not-expose",
              "emptyNote": "",
              "customer": {"name": "Alice", "ssn": "123-45-6789"},
              "items": [
                {"name": "Book", "internalSku": "x1"},
                {"name": "Pen", "internalSku": "x2"}
              ]
            }
            """;

      Object filtered = applier.applyFilter("orderCreated", payload);
      assertInstanceOf(JsonNode.class, filtered);
      JsonNode node = (JsonNode) filtered;
      assertEquals("ord-42", node.get("orderId").asText());
      assertEquals("Alice", node.get("customer").get("name").asText());
      assertFalse(node.get("customer").has("ssn"));
      assertFalse(node.has("secretToken"));
      assertEquals(2, node.get("items").size());
      assertEquals("Book", node.get("items").get(0).get("name").asText());
      assertFalse(node.get("items").get(0).has("internalSku"));

      // Toon returns a String.
      Object toon = applier.applyFilter("orderToon", payload);
      assertInstanceOf(String.class, toon);
      assertTrue(((String) toon).contains("ord-42"));
      assertFalse(((String) toon).contains("secretToken"));

      // Non-JSON passes through as raw String.
      assertEquals("plain-text-event", applier.applyFilter("orderCreated", "plain-text-event"));

      // Failing JSON patch falls back to unmodified original JsonNode.
      Object fallback = applier.applyFilter("brokenFilter", "{\"orderId\":\"ord-42\",\"keep\":true}");
      assertInstanceOf(JsonNode.class, fallback);
      assertEquals("ord-42", ((JsonNode) fallback).get("orderId").asText());
      assertTrue(((JsonNode) fallback).get("keep").asBoolean());
   }

   @Test
   void testApplyFilterBatch() {
      EventsFiltersApplier applier = buildApplier();

      List<Object> results = applier.applyFilterBatch("orderCreated", List.of(
            "{\"orderId\":\"1\",\"secret\":\"a\",\"customer\":{\"name\":\"Alice\",\"ssn\":\"111\"}}",
            "{\"orderId\":\"2\",\"secret\":\"b\",\"customer\":{\"name\":\"Bob\",\"ssn\":\"222\"}}"
      ));

      assertEquals(2, results.size());
      JsonNode first = (JsonNode) results.get(0);
      JsonNode second = (JsonNode) results.get(1);
      assertEquals("1", first.get("orderId").asText());
      assertEquals("Alice", first.get("customer").get("name").asText());
      assertFalse(first.has("secret"));
      assertEquals("2", second.get("orderId").asText());
      assertEquals("Bob", second.get("customer").get("name").asText());
      assertFalse(second.get("customer").has("ssn"));
   }

   @Test
   void testFilterPayloadSchemaRetainPatchAndToon() throws Exception {
      EventsFiltersApplier applier = buildApplier();

      ObjectNode originalSchema = (ObjectNode) MAPPER.readTree("""
            {
              "type": "object",
              "description": "Order created payload",
              "required": ["orderId", "internalSecret", "customer"],
              "properties": {
                "orderId": {"type": "string"},
                "internalSecret": {"type": "string"},
                "customer": {
                  "type": "object",
                  "required": ["name", "ssn"],
                  "properties": {
                    "name": {"type": "string"},
                    "ssn": {"type": "string"}
                  }
                },
                "items": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "required": ["name", "sku"],
                    "properties": {
                      "name": {"type": "string"},
                      "sku": {"type": "string"}
                    }
                  }
                }
              }
            }
            """);

      // jsonRetain prunes properties and required recursively (and never mutates originalSchema).
      ObjectNode retained = applier.filterPayloadSchema("orderCreated", originalSchema);
      assertTrue(originalSchema.get("properties").has("internalSecret"), "Original schema must not be mutated");
      assertTrue(retained.get("properties").has("orderId"));
      assertFalse(retained.get("properties").has("internalSecret"));
      assertEquals(List.of("orderId", "customer"),
            MAPPER.convertValue(retained.get("required"), List.class));
      assertTrue(retained.at("/properties/customer/properties/name").isObject());
      assertTrue(retained.at("/properties/customer/properties/ssn").isMissingNode());
      assertEquals(List.of("name"),
            MAPPER.convertValue(retained.at("/properties/customer/required"), List.class));
      assertTrue(retained.at("/properties/items/items/properties/name").isObject());
      assertTrue(retained.at("/properties/items/items/properties/sku").isMissingNode());

      // jsonPatches remove prunes matching properties and required entries.
      ObjectNode patched = applier.filterPayloadSchema("orderPatched", originalSchema);
      assertTrue(patched.get("properties").has("orderId"));
      assertFalse(patched.get("properties").has("internalSecret"));
      assertTrue(patched.at("/properties/customer/properties/name").isObject());
      assertTrue(patched.at("/properties/customer/properties/ssn").isMissingNode());

      // convertToToon turns payloadSchema into a string schema while preserving description.
      ObjectNode toonSchema = applier.filterPayloadSchema("orderToon", originalSchema);
      assertEquals("string", toonSchema.get("type").asText());
      assertEquals("Order created payload", toonSchema.get("description").asText());

      // Unfiltered event returns original schema untouched.
      assertSame(originalSchema, applier.filterPayloadSchema("unmatchedEvent", originalSchema));
   }
}

