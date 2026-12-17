package io.reshapr.proxy.mcp.events;

import io.reshapr.proxy.events.BrokerCapabilities;
import io.reshapr.proxy.events.EventHubFixture;
import io.reshapr.proxy.events.EventSubscription;
import io.reshapr.proxy.mcp.McpSchema;
import io.reshapr.proxy.mcp.ReshaprResourcesMcpResourceBuilder;
import io.reshapr.proxy.mcp.WorkCache;
import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;
import io.reshapr.proxy.registry.ExpositionEntry;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MCP mapping of AsyncAPI expositions: events resources (legacy path) and publishing tools.
 * @author laurent
 */
class AsyncAPIMcpEventsTest {

   final WorkCache workCache = new WorkCache(100);
   final EventHubFixture f = new EventHubFixture(new AsyncAPIChannelCatalog(workCache));

   @Test
   void resourceReadDeliversFilteredEventsOncePerSubscriber() throws Exception {
      EventSubscription sub = f.hub.subscribe(f.exposition, "alice", "1", null);
      f.broker.emit("orders.created", "{\"orderId\":\"a\",\"org\":\"other\"}");
      f.broker.emit("orders.created", "{\"orderId\":\"b\",\"org\":\"foobar\"}");
      f.broker.emit("orders.created", "{\"orderId\":\"c\",\"org\":\"foobar\"}");
      assertEquals(List.of("orderCreated"), sub.awaitUpdates(1, TimeUnit.SECONDS));

      McpSchema.ReadResourceRequest read = new McpSchema.ReadResourceRequest("events://orderCreated");
      AsyncAPIEventsMcpResourceBuilder builder = builder("1");
      JsonNode first = readBody(builder, read);
      assertEquals(2, first.get("events").size());
      assertEquals("b", first.get("events").get(0).get("payload").get("orderId").asText());
      assertEquals(0, first.get("lostEvents").asInt());
      assertEquals(0, readBody(builder, read).get("events").size());
   }

   @Test
   void overflowIsReportedAsLostEvents() throws Exception {
      f.hub.subscribe(f.exposition, "alice", "1", null);
      for (int i = 0; i < 15; i++) {
         f.broker.emit("orders.created", "{\"orderId\":\"" + i + "\",\"org\":\"foobar\"}");
      }
      JsonNode body = readBody(builder(null), new McpSchema.ReadResourceRequest("events://orderCreated"));
      assertEquals(10, body.get("events").size());
      assertEquals(5, body.get("lostEvents").asInt());
   }

   @Test
   void parsedDocumentIsInvalidatedWithItsArtifact() {
      AsyncAPIDocument first = AsyncAPIChannels.getDocument(f.exposition, workCache);
      assertSame(first, AsyncAPIChannels.getDocument(f.exposition, workCache));
      workCache.invalidateMajor(f.exposition.mainArtifact().id());
      assertNotSame(first, AsyncAPIChannels.getDocument(f.exposition, workCache));
   }

   @Test
   void documentKeepsProtocolBindingsRaw() {
      var document = AsyncAPIDocument.parse("""
            asyncapi: 3.0.0
            channels:
              orderCreated:
                address: orders.created
                bindings:
                  kafka: {topic: prod-orders-v2}
            operations:
              onOrderCreated:
                action: send
                channel: { $ref: '#/channels/orderCreated' }
            """);
      var channel = document.getChannelForOperation("onOrderCreated");
      assertEquals("orders.created", channel.address());
      assertEquals("prod-orders-v2", channel.bindings().get("kafka").get("topic").asText());
   }

   @Test
   void eventsFiltersSlimEventPayloadsSchemasAndResourceRead() throws Exception {
      String filtersYaml = """
            apiVersion: reshapr.io/v1alpha1
            kind: EventsFilters
            service:
              name: Orders
              version: '1.0.0'
            filters:
              orderCreated:
                jsonRetain:
                  - /orderId
                compact: true
            """;
      ArtifactEntry filterArtifact = new ArtifactEntry("ef-events-1", "events-filters.yaml", null,
            ArtifactEntryType.RESHAPR_EVENTS_FILTERS, false, filtersYaml);
      ExpositionEntry filteredExpo = new ExpositionEntry(f.exposition.id(), f.exposition.name(),
            f.exposition.service(), f.exposition.configuration(), f.exposition.mainArtifact(),
            List.of(filterArtifact));

      // Event type schema & inputSchema reflect the attached EventsFilters (org pruned, orderId kept).
      AsyncAPIMcpEventConverter converter = new AsyncAPIMcpEventConverter(filteredExpo, workCache, f.mapper,
            new BrokerCapabilities(true, true, true, false), true);
      McpEventsSchema.EventType type = converter.findEventType("orderCreated");
      assertNotNull(type);
      assertTrue(type.payloadSchema().get("properties").has("orderId"));
      assertFalse(type.payloadSchema().get("properties").has("org"));
      assertTrue(type.inputSchema().get("properties").has("orderId"));
      assertFalse(type.inputSchema().get("properties").has("org"));

      // Converter occurrence (used by events/poll, events/stream, and webhooks).
      McpEventsSchema.EventOccurrence occurrence = converter.toOccurrence("orderCreated", "evt-1", 1000L,
            "{\"orderId\":\"42\",\"org\":\"foobar\",\"internalSecret\":\"top-secret\",\"emptyNote\":\"\"}", "c1");
      assertInstanceOf(JsonNode.class, occurrence.data());
      JsonNode data = (JsonNode) occurrence.data();
      assertEquals("42", data.get("orderId").asText());
      assertFalse(data.has("org"));
      assertFalse(data.has("internalSecret"));
      assertFalse(data.has("emptyNote"));

      // Resource read path (used by subscriptions/listen + resources/read, batch filtered).
      f.hub.subscribe(f.exposition, "alice", "sub-filter", null);
      f.broker.emit("orders.created",
            "{\"orderId\":\"99\",\"org\":\"foobar\",\"internalSecret\":\"hide-me\",\"note\":null}");
      AsyncAPIEventsMcpResourceBuilder resourceBuilder = new AsyncAPIEventsMcpResourceBuilder(filteredExpo,
            new ReshaprResourcesMcpResourceBuilder(filteredExpo.service(), List.of(), workCache, f.mapper, null),
            workCache, f.mapper, f.hub, "alice", "sub-filter");
      JsonNode body = readBody(resourceBuilder, new McpSchema.ReadResourceRequest("events://orderCreated"));
      assertEquals(1, body.get("events").size());
      JsonNode payload = body.get("events").get(0).get("payload");
      assertEquals("99", payload.get("orderId").asText());
      assertFalse(payload.has("org"));
      assertFalse(payload.has("internalSecret"));
      assertFalse(payload.has("note"));
   }

   private AsyncAPIEventsMcpResourceBuilder builder(String subscriptionId) {
      return new AsyncAPIEventsMcpResourceBuilder(f.exposition,
            new ReshaprResourcesMcpResourceBuilder(f.exposition.service(), List.of(), workCache, f.mapper, null),
            workCache, f.mapper, f.hub, "alice", subscriptionId);
   }

   private JsonNode readBody(AsyncAPIEventsMcpResourceBuilder builder, McpSchema.ReadResourceRequest read) throws Exception {
      var contents = builder.readResource(read, f.exposition.configuration());
      return f.mapper.readTree(((McpSchema.TextResourceContents) contents.getFirst()).text());
   }
}
