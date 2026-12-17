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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies filters defined in an {@code EventsFilters} artifact to MCP Events: both runtime event
 * payloads (single events or batches) and the advertised {@code payloadSchema} / {@code inputSchema}
 * of exposed event types.
 * @author vaishnav
 */
public class EventsFiltersApplier extends AbstractOutputFiltersApplier {

   private static final String CACHE_KEYS_PREFIX = "ef-";

   /**
    * Creates an EventsFiltersApplier for the given service and attached artifacts.
    * @param service the service entry
    * @param attachedArtifacts the list of attached artifacts, or null if none
    * @param workCache the work cache to use for caching
    */
   public EventsFiltersApplier(ServiceEntry service, @Nullable List<ArtifactEntry> attachedArtifacts,
                               WorkCache workCache) {
      super(service, attachedArtifacts, workCache, ArtifactEntryType.RESHAPR_EVENTS_FILTERS, CACHE_KEYS_PREFIX);
   }

   /**
    * Returns whether the given attached artifacts include at least one {@code EventsFilters} artifact.
    */
   public static boolean hasFilterArtifact(@Nullable List<ArtifactEntry> attachedArtifacts) {
      return hasArtifactOfType(attachedArtifacts, ArtifactEntryType.RESHAPR_EVENTS_FILTERS);
   }

   /**
    * Apply the event filter (if any) for {@code eventName} on a single raw payload, returning a
    * {@link JsonNode} directly (avoiding an extra serialize/parse round-trip) or a {@link String}
    * when Toon encoding is enabled or the payload is not valid JSON.
    * @param eventName the AsyncAPI channel key (event type name)
    * @param payload the raw event payload string
    * @return the filtered {@link JsonNode}, Toon-encoded {@link String}, or original parsed/raw payload
    */
   public Object applyFilter(String eventName, String payload) {
      return applyFilterToData(eventName, payload);
   }

   /**
    * Apply the event filter (if any) for {@code eventName} across a batch of raw payloads, resolving
    * the compiled filter once for the whole batch.
    * @param eventName the AsyncAPI channel key (event type name)
    * @param payloads the raw event payload strings
    * @return filtered payload objects in the same order as {@code payloads}
    */
   public List<Object> applyFilterBatch(String eventName, List<String> payloads) {
      if (payloads.isEmpty()) {
         return List.of();
      }
      CompiledFilter filter = getFilterForTarget(eventName);
      List<Object> results = new ArrayList<>(payloads.size());
      for (String payload : payloads) {
         results.add(applyFilterToData(eventName, filter, payload));
      }
      return results;
   }

   /**
    * Transform an event type's JSON Schema ({@code payloadSchema}) to reflect the attached filter for
    * {@code eventName}. Keeps {@code payloadSchema} and derived {@code inputSchema} consistent with
    * what clients will actually receive:
    * <ul>
    *   <li>{@code jsonRetain}: retains only the matching property branches and prunes {@code required}</li>
    *   <li>{@code jsonPatches} {@code remove} ops: removes matching properties and {@code required} entries</li>
    *   <li>{@code convertToToon}: replaces the schema with a {@code string} schema</li>
    * </ul>
    * Returns {@code payloadSchema} untouched when no filter applies. Never mutates the input node.
    * @param eventName the AsyncAPI channel key (event type name)
    * @param payloadSchema the original AsyncAPI message payload schema, or null
    * @return a filtered copy of the schema, or {@code payloadSchema} unchanged if no filter applies
    */
   public @Nullable ObjectNode filterPayloadSchema(String eventName, @Nullable ObjectNode payloadSchema) {
      if (payloadSchema == null) {
         return null;
      }
      CompiledFilter filter = getFilterForTarget(eventName);
      if (filter == null) {
         return payloadSchema;
      }

      if (filter.convertToToon()) {
         ObjectNode toonSchema = JSON_MAPPER.createObjectNode();
         toonSchema.put("type", "string");
         if (payloadSchema.has("description")) {
            toonSchema.set("description", payloadSchema.get("description").deepCopy());
         }
         return toonSchema;
      }

      ObjectNode schema = payloadSchema.deepCopy();

      if (filter.retainPaths() != null) {
         schema = retainSchema(schema, filter.retainPaths());
      }

      if (filter.patchesNode() != null) {
         applySchemaPatchRemovals(schema, filter.patchesNode());
      }

      return schema;
   }

   private static ObjectNode retainSchema(ObjectNode sourceSchema, RetainSegment[][] retainPaths) {
      if (!(sourceSchema.get("properties") instanceof ObjectNode)) {
         return sourceSchema;
      }
      ObjectNode result = copySchemaMetadata(sourceSchema);
      ObjectNode targetProperties = result.putObject("properties");
      for (RetainSegment[] path : retainPaths) {
         retainSchemaPath(sourceSchema, targetProperties, path, 0);
      }
      pruneRequired(result, targetProperties);
      return result;
   }

   private static void retainSchemaPath(ObjectNode sourceSchema, ObjectNode targetProperties,
                                        RetainSegment[] segments, int index) {
      if (index >= segments.length) {
         return;
      }
      JsonNode sourceProps = sourceSchema.get("properties");
      if (!(sourceProps instanceof ObjectNode sourceProperties)) {
         return;
      }
      String propName = segments[index].name();
      JsonNode propSchema = sourceProperties.get(propName);
      if (propSchema == null) {
         return;
      }

      if (index == segments.length - 1) {
         // Terminal segment: retain the entire property schema subtree.
         targetProperties.set(propName, propSchema.deepCopy());
         return;
      }

      if (!(propSchema instanceof ObjectNode propObj)) {
         return;
      }

      // Nested object schema with "properties".
      if (propObj.get("properties") instanceof ObjectNode) {
         ObjectNode nestedTarget = targetProperties.get(propName) instanceof ObjectNode existing
               ? existing : copySchemaMetadata(propObj);
         ObjectNode nestedTargetProps = nestedTarget.get("properties") instanceof ObjectNode existingProps
               ? existingProps : nestedTarget.putObject("properties");
         retainSchemaPath(propObj, nestedTargetProps, segments, index + 1);
         pruneRequired(nestedTarget, nestedTargetProps);
         targetProperties.set(propName, nestedTarget);
         return;
      }

      // Array schema with object "items".
      if (propObj.get("items") instanceof ObjectNode itemsObj && itemsObj.get("properties") instanceof ObjectNode) {
         int nextIndex = index + 1;
         // Skip numeric array index segment (e.g. /items/0/name -> /items/name at schema level).
         if (nextIndex < segments.length && segments[nextIndex].arrayIndex() >= 0) {
            nextIndex++;
         }
         if (nextIndex >= segments.length) {
            targetProperties.set(propName, propObj.deepCopy());
            return;
         }
         ObjectNode arrayTarget = targetProperties.get(propName) instanceof ObjectNode existing
               ? existing : copySchemaMetadata(propObj);
         ObjectNode itemTarget = arrayTarget.get("items") instanceof ObjectNode existingItem
               ? existingItem : copySchemaMetadata(itemsObj);
         ObjectNode itemTargetProps = itemTarget.get("properties") instanceof ObjectNode existingItemProps
               ? existingItemProps : itemTarget.putObject("properties");
         retainSchemaPath(itemsObj, itemTargetProps, segments, nextIndex);
         pruneRequired(itemTarget, itemTargetProps);
         arrayTarget.set("items", itemTarget);
         targetProperties.set(propName, arrayTarget);
      }
   }

   private static void applySchemaPatchRemovals(ObjectNode schema, JsonNode patchesNode) {
      for (JsonNode opNode : patchesNode) {
         if (!"remove".equals(opNode.path("op").asText())) {
            continue;
         }
         String path = opNode.path("path").asText("");
         if (!path.startsWith("/") || path.length() <= 1) {
            continue;
         }
         String[] segments = path.substring(1).split("/");
         removeSchemaPath(schema, segments, 0);
      }
   }

   private static void removeSchemaPath(ObjectNode currentSchema, String[] segments, int index) {
      if (index >= segments.length) {
         return;
      }
      if (!(currentSchema.get("properties") instanceof ObjectNode props)) {
         return;
      }
      String name = segments[index];
      if (index == segments.length - 1) {
         props.remove(name);
         pruneRequired(currentSchema, props);
         return;
      }
      JsonNode child = props.get(name);
      if (!(child instanceof ObjectNode childObj)) {
         return;
      }
      if (childObj.get("properties") instanceof ObjectNode) {
         removeSchemaPath(childObj, segments, index + 1);
      } else if (childObj.get("items") instanceof ObjectNode itemsObj) {
         int nextIndex = index + 1;
         if (nextIndex < segments.length && parseNonNegativeInt(segments[nextIndex]) >= 0) {
            nextIndex++;
         }
         if (nextIndex < segments.length) {
            removeSchemaPath(itemsObj, segments, nextIndex);
         }
      }
   }

   /** Copy schema keywords (type, description, etc.) while excluding properties/items so they can be rebuilt cleanly. */
   private static ObjectNode copySchemaMetadata(ObjectNode source) {
      ObjectNode copy = JSON_MAPPER.createObjectNode();
      source.fields().forEachRemaining(entry -> {
         String key = entry.getKey();
         if (!"properties".equals(key) && !"items".equals(key)) {
            copy.set(key, entry.getValue().deepCopy());
         }
      });
      return copy;
   }

   /** Keep only entries in {@code required} that still exist in {@code properties}. */
   private static void pruneRequired(ObjectNode schema, ObjectNode properties) {
      if (!(schema.get("required") instanceof ArrayNode required)) {
         return;
      }
      ArrayNode pruned = JSON_MAPPER.createArrayNode();
      for (JsonNode req : required) {
         if (req.isTextual() && properties.has(req.asText())) {
            pruned.add(req.asText());
         }
      }
      if (pruned.isEmpty()) {
         schema.remove("required");
      } else {
         schema.set("required", pruned);
      }
   }
}

