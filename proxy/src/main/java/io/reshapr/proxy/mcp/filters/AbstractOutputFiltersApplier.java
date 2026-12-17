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

import io.reshapr.json.ObjectMapperFactory;
import io.reshapr.proxy.mcp.WorkCache;
import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;
import io.reshapr.proxy.registry.ServiceEntry;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.SegmentedStringWriter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flipkart.zjsonpatch.JsonPatch;
import dev.toonformat.jtoon.JToon;
import jakarta.annotation.Nullable;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared base class for compiling, caching, and applying payload filters ({@code jsonRetain},
 * {@code jsonPatches}, {@code compact}, {@code convertToToon}) across both tool outputs
 * ({@link ToolsOutputFiltersApplier}) and MCP events ({@link EventsFiltersApplier}).
 * @author vaishnav
 */
public abstract class AbstractOutputFiltersApplier {

   private static final Logger logger = Logger.getLogger(AbstractOutputFiltersApplier.class);

   protected static final ObjectMapper YAML_MAPPER = ObjectMapperFactory.getYamlObjectMapper();
   protected static final ObjectMapper JSON_MAPPER = ObjectMapperFactory.getJsonObjectMapper();

   private final ServiceEntry service;
   private final List<ArtifactEntry> attachedArtifacts;
   private final WorkCache workCache;
   private final ArtifactEntryType artifactType;
   private final String cacheKeysPrefix;

   private boolean filtersResolved;
   private @Nullable Map<String, CompiledFilter> compiledFilters;

   /** Pre-parsed segment of a JSON Pointer path used by {@code jsonRetain}. */
   protected record RetainSegment(String name, int arrayIndex) {
   }

   /**
    * Pre-compiled prefix trie node for streaming {@code jsonRetain}: allows {@link JsonParser#skipChildren()}
    * to discard unretained subtrees without allocating DOM {@link JsonNode}s.
    */
   protected static final class RetainTrieNode {
      boolean terminal;
      @Nullable Map<String, RetainTrieNode> children;

      RetainTrieNode child(String name) {
         if (children == null) {
            children = new HashMap<>(4);
         }
         return children.computeIfAbsent(name, _ -> new RetainTrieNode());
      }

      @Nullable RetainTrieNode get(String name) {
         return children != null ? children.get(name) : null;
      }
   }

   /** Pre-compiled filter definition cached per artifact to avoid per-call allocations and parsing. */
   protected record CompiledFilter(@Nullable RetainSegment[][] retainPaths, boolean hasOverlappingRetainPaths,
                                   @Nullable RetainTrieNode streamingRetainTrie, @Nullable JsonNode patchesNode,
                                   boolean compact, boolean convertToToon) {
   }

   /**
    * Creates a filter applier for the given service, attached artifacts, and target artifact type.
    * @param service the service entry
    * @param attachedArtifacts the list of attached artifacts, or null if none
    * @param workCache the work cache used to cache compiled filter definitions
    * @param artifactType the artifact type handled by this applier
    * @param cacheKeysPrefix the prefix used when storing compiled filters in {@code workCache}
    */
   protected AbstractOutputFiltersApplier(ServiceEntry service, @Nullable List<ArtifactEntry> attachedArtifacts,
                                          WorkCache workCache, ArtifactEntryType artifactType,
                                          String cacheKeysPrefix) {
      this.service = service;
      this.attachedArtifacts = attachedArtifacts;
      this.workCache = workCache;
      this.artifactType = artifactType;
      this.cacheKeysPrefix = cacheKeysPrefix;
   }

   /** Returns whether the attached artifacts contain at least one artifact of the given type. */
   protected static boolean hasArtifactOfType(@Nullable List<ArtifactEntry> attachedArtifacts,
                                              ArtifactEntryType type) {
      if (attachedArtifacts == null || attachedArtifacts.isEmpty()) {
         return false;
      }
      for (ArtifactEntry artifact : attachedArtifacts) {
         if (type.equals(artifact.type())) {
            return true;
         }
      }
      return false;
   }

   /**
    * Check if there are any filters available for the service.
    * @return true if a matching filter artifact with at least one filter is attached
    */
   public boolean hasFilters() {
      Map<String, CompiledFilter> filters = getCompiledFilters();
      return filters != null && !filters.isEmpty();
   }

   /** Get the compiled filter definition for a specific target (tool name or event channel key). */
   protected @Nullable CompiledFilter getFilterForTarget(String targetName) {
      Map<String, CompiledFilter> filters = getCompiledFilters();
      return filters != null ? filters.get(targetName) : null;
   }

   /**
    * Apply the filter (if any) for {@code targetName} on a raw string payload and return a filtered string.
    */
   protected String applyFilterToString(String targetName, String responseContent) {
      CompiledFilter filter = getFilterForTarget(targetName);
      if (filter == null) {
         return responseContent;
      }

      try {
         String result;
         if (filter.streamingRetainTrie() != null && filter.patchesNode() == null && !filter.compact()) {
            // Fast path: stream retained tokens straight to a String with zero JsonNode DOM allocations.
            result = streamRetainToString(responseContent, filter.streamingRetainTrie());
            if (result == null) {
               return responseContent;
            }
         } else {
            JsonNode responseNode = parseAndTransform(responseContent, filter);
            if (responseNode == null) {
               return responseContent;
            }
            result = JSON_MAPPER.writeValueAsString(responseNode);
         }

         if (filter.convertToToon()) {
            result = JToon.encodeJson(result);
         }
         return result;
      } catch (Exception e) {
         logger.warnf("Cannot apply filter for '%s', returning original content: %s", targetName, e.getMessage());
         return responseContent;
      }
   }

   /**
    * Apply a pre-resolved {@code filter} (or parse directly when null) and return structured JSON data
    * ({@link JsonNode}) without an extra serialize/parse round-trip, or a {@link String} when Toon encoding
    * is enabled or the payload is not valid JSON.
    */
   protected Object applyFilterToData(String targetName, @Nullable CompiledFilter filter, String payload) {
      if (filter == null) {
         try {
            JsonNode parsed = JSON_MAPPER.readTree(payload);
            return parsed != null ? parsed : payload;
         } catch (Exception e) {
            return payload;
         }
      }

      try {
         JsonNode transformed = parseAndTransform(payload, filter);
         if (transformed == null) {
            return payload;
         }
         if (filter.convertToToon()) {
            return JToon.encodeJson(JSON_MAPPER.writeValueAsString(transformed));
         }
         return transformed;
      } catch (Exception e) {
         logger.warnf("Cannot apply filter for '%s', returning original payload: %s", targetName, e.getMessage());
         try {
            JsonNode fallback = JSON_MAPPER.readTree(payload);
            return fallback != null ? fallback : payload;
         } catch (Exception ignored) {
            return payload;
         }
      }
   }

   /** Convenience overload that looks up the compiled filter for {@code targetName}. */
   protected Object applyFilterToData(String targetName, String payload) {
      return applyFilterToData(targetName, getFilterForTarget(targetName), payload);
   }

   private @Nullable JsonNode parseAndTransform(String json, CompiledFilter filter) throws IOException {
      boolean compactInline = filter.streamingRetainTrie() != null && filter.patchesNode() == null && filter.compact();
      JsonNode responseNode;
      if (filter.streamingRetainTrie() != null) {
         responseNode = parseWithStreamingRetain(json, filter.streamingRetainTrie(), compactInline);
         if (responseNode == null) {
            return null;
         }
      } else {
         responseNode = JSON_MAPPER.readTree(json);
         if (responseNode == null) {
            return null;
         }
         if (filter.retainPaths() != null) {
            responseNode = applyRetain(responseNode, filter.retainPaths(), filter.hasOverlappingRetainPaths());
         }
      }

      if (filter.patchesNode() != null) {
         responseNode = JsonPatch.apply(filter.patchesNode(), responseNode);
      }

      if (filter.compact() && !compactInline) {
         responseNode = applyCompaction(responseNode);
      }
      return responseNode;
   }

   /**
    * Stream JSON tokens matching {@code trie} directly from {@link JsonParser} to {@link JsonGenerator},
    * skipping unretained subtrees without allocating any intermediate {@link JsonNode} DOM.
    */
   private static @Nullable String streamRetainToString(String json, RetainTrieNode trie) throws IOException {
      JsonFactory factory = JSON_MAPPER.getFactory();
      SegmentedStringWriter writer = new SegmentedStringWriter(factory._getBufferRecycler());
      try (JsonParser parser = factory.createParser(json);
           JsonGenerator generator = factory.createGenerator(writer)) {
         JsonToken first = parser.nextToken();
         if (first == null) {
            return null;
         }
         if (first == JsonToken.START_OBJECT) {
            writeRetainedObject(parser, generator, trie);
         } else if (first == JsonToken.START_ARRAY) {
            writeRetainedArray(parser, generator, trie);
         } else {
            generator.copyCurrentStructure(parser);
         }
         if (parser.nextToken() != null) {
            throw new IOException("Unexpected trailing token in JSON payload");
         }
      }
      return writer.getAndClear();
   }

   private static void writeRetainedObject(JsonParser parser, JsonGenerator generator, RetainTrieNode trie)
         throws IOException {
      generator.writeStartObject();
      while (parser.nextToken() != JsonToken.END_OBJECT) {
         String fieldName = parser.currentName();
         JsonToken valueToken = parser.nextToken();
         RetainTrieNode childTrie = trie.get(fieldName);
         if (childTrie == null) {
            parser.skipChildren();
         } else if (childTrie.terminal) {
            generator.writeFieldName(fieldName);
            generator.copyCurrentStructure(parser);
         } else if (valueToken == JsonToken.START_OBJECT) {
            generator.writeFieldName(fieldName);
            writeRetainedObject(parser, generator, childTrie);
         } else if (valueToken == JsonToken.START_ARRAY) {
            generator.writeFieldName(fieldName);
            writeRetainedArray(parser, generator, childTrie);
         } else {
            parser.skipChildren();
         }
      }
      generator.writeEndObject();
   }

   private static void writeRetainedArray(JsonParser parser, JsonGenerator generator, RetainTrieNode trie)
         throws IOException {
      generator.writeStartArray();
      while (parser.nextToken() != JsonToken.END_ARRAY) {
         if (parser.currentToken() == JsonToken.START_OBJECT) {
            writeRetainedObject(parser, generator, trie);
         } else {
            generator.copyCurrentStructure(parser);
         }
      }
      generator.writeEndArray();
   }

   /**
    * Parse JSON directly into a slimmed {@link JsonNode} matching {@code trie}, skipping unretained
    * fields and subtrees via {@link JsonParser#skipChildren()}. When {@code compact} is true, sparse
    * values are pruned inline so no second tree walk is needed.
    */
   private static @Nullable JsonNode parseWithStreamingRetain(String json, RetainTrieNode trie, boolean compact)
         throws IOException {
      try (JsonParser parser = JSON_MAPPER.createParser(json)) {
         JsonToken first = parser.nextToken();
         if (first == null) {
            return null;
         }
         JsonNode result;
         if (first == JsonToken.START_OBJECT) {
            result = readRetainedObject(parser, trie, compact);
         } else if (first == JsonToken.START_ARRAY) {
            result = readRetainedArray(parser, trie, compact);
         } else {
            result = readJsonNode(parser, compact);
         }
         if (parser.nextToken() != null) {
            throw new IOException("Unexpected trailing token in JSON payload");
         }
         return result;
      }
   }

   private static ObjectNode readRetainedObject(JsonParser parser, RetainTrieNode trie, boolean compact)
         throws IOException {
      ObjectNode result = JSON_MAPPER.createObjectNode();
      while (parser.nextToken() != JsonToken.END_OBJECT) {
         String fieldName = parser.currentName();
         JsonToken valueToken = parser.nextToken();
         RetainTrieNode childTrie = trie.get(fieldName);
         if (childTrie == null) {
            parser.skipChildren();
         } else if (childTrie.terminal) {
            JsonNode value = readJsonNode(parser, compact);
            if (!compact || !isSparseValue(value)) {
               result.set(fieldName, value);
            }
         } else if (valueToken == JsonToken.START_OBJECT) {
            ObjectNode nested = readRetainedObject(parser, childTrie, compact);
            if (!compact || !nested.isEmpty()) {
               result.set(fieldName, nested);
            }
         } else if (valueToken == JsonToken.START_ARRAY) {
            ArrayNode array = readRetainedArray(parser, childTrie, compact);
            if (!compact || !array.isEmpty()) {
               result.set(fieldName, array);
            }
         } else {
            parser.skipChildren();
         }
      }
      return result;
   }

   private static ArrayNode readRetainedArray(JsonParser parser, RetainTrieNode trie, boolean compact)
         throws IOException {
      ArrayNode array = JSON_MAPPER.createArrayNode();
      while (parser.nextToken() != JsonToken.END_ARRAY) {
         JsonNode element = parser.currentToken() == JsonToken.START_OBJECT
               ? readRetainedObject(parser, trie, compact)
               : readJsonNode(parser, compact);
         if (!compact || !isSparseValue(element)) {
            array.add(element);
         }
      }
      return array;
   }

   /** Read a JSON value directly from {@code parser} into a {@link JsonNode} without creating a DeserializationContext. */
   private static JsonNode readJsonNode(JsonParser parser, boolean compact) throws IOException {
      JsonNodeFactory factory = JSON_MAPPER.getNodeFactory();
      return switch (parser.currentToken()) {
         case VALUE_STRING -> factory.textNode(parser.getText());
         case VALUE_NUMBER_INT -> switch (parser.getNumberType()) {
            case INT -> factory.numberNode(parser.getIntValue());
            case LONG -> factory.numberNode(parser.getLongValue());
            default -> factory.numberNode(parser.getBigIntegerValue());
         };
         case VALUE_NUMBER_FLOAT -> parser.getNumberType() == JsonParser.NumberType.BIG_DECIMAL
               ? factory.numberNode(parser.getDecimalValue())
               : factory.numberNode(parser.getDoubleValue());
         case VALUE_TRUE -> factory.booleanNode(true);
         case VALUE_FALSE -> factory.booleanNode(false);
         case VALUE_NULL -> factory.nullNode();
         case START_OBJECT -> {
            ObjectNode obj = factory.objectNode();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
               String name = parser.currentName();
               parser.nextToken();
               JsonNode value = readJsonNode(parser, compact);
               if (!compact || !isSparseValue(value)) {
                  obj.set(name, value);
               }
            }
            yield obj;
         }
         case START_ARRAY -> {
            ArrayNode arr = factory.arrayNode();
            while (parser.nextToken() != JsonToken.END_ARRAY) {
               JsonNode element = readJsonNode(parser, compact);
               if (!compact || !isSparseValue(element)) {
                  arr.add(element);
               }
            }
            yield arr;
         }
         default -> JSON_MAPPER.readTree(parser);
      };
   }

   /**
    * Retrieve the aggregated compiled filters across all attached artifacts of {@link #artifactType}.
    * Each artifact is parsed, compiled, and cached individually; first declaring artifact wins on collision.
    * When a single filter artifact is attached, its cached map is reused directly with zero allocations.
    */
   private @Nullable Map<String, CompiledFilter> getCompiledFilters() {
      if (filtersResolved) {
         return compiledFilters;
      }
      filtersResolved = true;
      if (attachedArtifacts == null || attachedArtifacts.isEmpty()) {
         return null;
      }

      Map<String, CompiledFilter> single = null;
      Map<String, CompiledFilter> merged = null;
      for (ArtifactEntry artifact : attachedArtifacts) {
         if (!artifactType.equals(artifact.type())) {
            continue;
         }
         Map<String, CompiledFilter> artifactFilters = getCompiledFiltersForArtifact(artifact);
         if (artifactFilters == null || artifactFilters.isEmpty()) {
            continue;
         }
         if (single == null && merged == null) {
            single = artifactFilters;
         } else {
            if (merged == null) {
               merged = new HashMap<>(single);
               single = null;
            }
            for (Map.Entry<String, CompiledFilter> entry : artifactFilters.entrySet()) {
               merged.putIfAbsent(entry.getKey(), entry.getValue());
            }
         }
      }

      compiledFilters = merged != null ? Collections.unmodifiableMap(merged) : single;
      return compiledFilters;
   }

   @SuppressWarnings("unchecked")
   private @Nullable Map<String, CompiledFilter> getCompiledFiltersForArtifact(ArtifactEntry artifact) {
      if (workCache != null && workCache.get(artifact.id(), cacheKeysPrefix) instanceof Map<?, ?> cached) {
         logger.tracef("Got a cached value of compiled %s for artifact '%s'", artifactType, artifact.id());
         return (Map<String, CompiledFilter>) cached;
      }
      try {
         JsonNode artifactNode = YAML_MAPPER.readTree(artifact.content());
         JsonNode filtersNode = artifactNode != null ? artifactNode.get("filters") : null;
         if (filtersNode == null || !filtersNode.isObject()) {
            return null;
         }
         Map<String, CompiledFilter> compiled = new HashMap<>();
         Iterator<Map.Entry<String, JsonNode>> fields = filtersNode.fields();
         while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getValue() != null && entry.getValue().isObject()) {
               compiled.put(entry.getKey(), compileFilter(entry.getValue()));
            }
         }
         Map<String, CompiledFilter> result = Collections.unmodifiableMap(compiled);
         if (workCache != null && !result.isEmpty()) {
            workCache.set(artifact.id(), cacheKeysPrefix, result);
         }
         return result;
      } catch (Exception e) {
         logger.errorf(e, "Cannot read Reshapr %s artifact '%s' for service '%s'",
               artifactType, artifact.id(), service != null ? service.id() : "unknown");
         return null;
      }
   }

   private static CompiledFilter compileFilter(JsonNode filterNode) {
      RetainSegment[][] retainPaths = null;
      boolean overlapping = false;
      RetainTrieNode streamingRetainTrie = null;
      JsonNode retainNode = filterNode.get("jsonRetain");
      if (retainNode != null && retainNode.isArray()) {
         Set<String> uniquePaths = new LinkedHashSet<>();
         for (JsonNode pathNode : retainNode) {
            String path = pathNode.asText();
            if (path != null && !path.isEmpty()) {
               uniquePaths.add(path);
            }
         }
         boolean hasNumericSegment = false;
         List<RetainSegment[]> parsedPaths = new ArrayList<>(uniquePaths.size());
         for (String path : uniquePaths) {
            String trimmed = path.startsWith("/") ? path.substring(1) : path;
            String[] rawSegments = trimmed.split("/");
            RetainSegment[] segments = new RetainSegment[rawSegments.length];
            for (int i = 0; i < rawSegments.length; i++) {
               int idx = parseNonNegativeInt(rawSegments[i]);
               if (idx >= 0) {
                  hasNumericSegment = true;
               }
               segments[i] = new RetainSegment(rawSegments[i], idx);
            }
            parsedPaths.add(segments);
         }
         retainPaths = parsedPaths.toArray(new RetainSegment[0][]);
         overlapping = detectOverlappingPaths(retainPaths);
         if (!hasNumericSegment) {
            streamingRetainTrie = buildRetainTrie(retainPaths);
         }
      }

      JsonNode patchesNode = filterNode.get("jsonPatches");
      if (patchesNode == null || !patchesNode.isArray()) {
         patchesNode = null;
      }

      boolean compact = isCompactEnabled(filterNode.get("compact"));
      JsonNode convertToToonNode = filterNode.get("convertToToon");
      boolean convertToToon = convertToToonNode != null && convertToToonNode.asBoolean();

      return new CompiledFilter(retainPaths, overlapping, streamingRetainTrie, patchesNode, compact, convertToToon);
   }

   private static RetainTrieNode buildRetainTrie(RetainSegment[][] retainPaths) {
      RetainTrieNode root = new RetainTrieNode();
      for (RetainSegment[] segments : retainPaths) {
         RetainTrieNode current = root;
         for (RetainSegment segment : segments) {
            current = current.child(segment.name());
         }
         current.terminal = true;
      }
      return root;
   }

   protected static int parseNonNegativeInt(String segment) {
      if (segment.isEmpty()) {
         return -1;
      }
      int value = 0;
      for (int i = 0; i < segment.length(); i++) {
         char c = segment.charAt(i);
         if (c < '0' || c > '9') {
            return -1;
         }
         if (value > (Integer.MAX_VALUE - (c - '0')) / 10) {
            return -1;
         }
         value = value * 10 + (c - '0');
      }
      return value;
   }

   private static boolean detectOverlappingPaths(RetainSegment[][] paths) {
      for (int i = 0; i < paths.length; i++) {
         for (int j = i + 1; j < paths.length; j++) {
            if (isPrefix(paths[i], paths[j]) || isPrefix(paths[j], paths[i])) {
               return true;
            }
         }
      }
      return false;
   }

   private static boolean isPrefix(RetainSegment[] prefix, RetainSegment[] candidate) {
      if (prefix.length > candidate.length) {
         return false;
      }
      for (int i = 0; i < prefix.length; i++) {
         if (!prefix[i].name().equals(candidate[i].name())) {
            return false;
         }
      }
      return true;
   }

   private JsonNode applyRetain(JsonNode responseNode, RetainSegment[][] retainPaths, boolean needsDeepCopy) {
      if (responseNode.isObject()) {
         return retainFields((ObjectNode) responseNode, retainPaths, needsDeepCopy);
      } else if (responseNode.isArray()) {
         ArrayNode result = JSON_MAPPER.createArrayNode();
         for (JsonNode element : responseNode) {
            if (element.isObject()) {
               result.add(retainFields((ObjectNode) element, retainPaths, needsDeepCopy));
            } else {
               result.add(element);
            }
         }
         return result;
      }
      return responseNode;
   }

   private ObjectNode retainFields(ObjectNode objectNode, RetainSegment[][] retainPaths, boolean needsDeepCopy) {
      ObjectNode result = JSON_MAPPER.createObjectNode();
      for (RetainSegment[] segments : retainPaths) {
         copyPath(objectNode, result, segments, 0, needsDeepCopy);
      }
      return result;
   }

   private void copyPath(JsonNode source, ObjectNode result, RetainSegment[] segments, int index, boolean needsDeepCopy) {
      if (source == null || index >= segments.length) {
         return;
      }
      String segment = segments[index].name();
      JsonNode child = source.get(segment);
      if (child == null) {
         return;
      }

      if (index == segments.length - 1) {
         result.set(segment, needsDeepCopy && child.isContainerNode() ? child.deepCopy() : child);
      } else {
         if (child.isObject()) {
            JsonNode existing = result.get(segment);
            ObjectNode nestedResult = existing != null && existing.isObject()
                  ? (ObjectNode) existing : JSON_MAPPER.createObjectNode();
            copyPath(child, nestedResult, segments, index + 1, needsDeepCopy);
            result.set(segment, nestedResult);
         } else if (child.isArray()) {
            int arrayIndex = index + 1 < segments.length ? segments[index + 1].arrayIndex() : -1;
            if (arrayIndex >= 0 && arrayIndex < child.size()) {
               JsonNode element = child.get(arrayIndex);
               ArrayNode arrayResult = JSON_MAPPER.createArrayNode();

               if (element.isObject()) {
                  ObjectNode elementResult = JSON_MAPPER.createObjectNode();
                  copyPath(element, elementResult, segments, index + 2, needsDeepCopy);
                  arrayResult.add(elementResult);
               } else {
                  arrayResult.add(element);
               }

               result.set(segment, arrayResult);
            } else {
               ArrayNode arrayResult = JSON_MAPPER.createArrayNode();
               for (JsonNode element : child) {
                  if (element.isObject()) {
                     ObjectNode elementResult = JSON_MAPPER.createObjectNode();
                     copyPath(element, elementResult, segments, index + 1, needsDeepCopy);
                     arrayResult.add(elementResult);
                  } else {
                     arrayResult.add(element);
                  }
               }
               result.set(segment, arrayResult);
            }
         }
      }
   }

   private static boolean isCompactEnabled(@Nullable JsonNode compactNode) {
      if (compactNode == null) {
         return false;
      }
      if (compactNode.isBoolean()) {
         return compactNode.asBoolean();
      }
      return compactNode.isObject();
   }

   private JsonNode applyCompaction(JsonNode responseNode) {
      return pruneNode(responseNode);
   }

   private JsonNode pruneNode(JsonNode node) {
      if (node.isObject()) {
         ObjectNode objectNode = (ObjectNode) node;
         Iterator<Map.Entry<String, JsonNode>> fields = objectNode.fields();
         while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode child = entry.getValue();

            if (child.isContainerNode()) {
               pruneNode(child);
            }

            if (isSparseValue(child)) {
               fields.remove();
            }
         }
      } else if (node.isArray()) {
         ArrayNode arrayNode = (ArrayNode) node;
         Iterator<JsonNode> elements = arrayNode.elements();
         while (elements.hasNext()) {
            JsonNode element = elements.next();
            if (element.isContainerNode()) {
               pruneNode(element);
            }

            if (isSparseValue(element)) {
               elements.remove();
            }
         }
      }
      return node;
   }

   private static boolean isSparseValue(JsonNode node) {
      if (node.isNull()) {
         return true;
      }
      if (node.isTextual() && node.asText().isEmpty()) {
         return true;
      }
      if (node.isArray() && node.isEmpty()) {
         return true;
      }
      if (node.isObject() && node.isEmpty()) {
         return true;
      }
      return false;
   }
}

