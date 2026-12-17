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

import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flipkart.zjsonpatch.JsonPatch;
import dev.toonformat.jtoon.JToon;

import java.io.IOException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Snapshot of the pre-optimization {@code ToolsOutputFiltersApplier} algorithm, kept isolated here
 * so {@link EventsOutputFilterBenchmark} can compare legacy DOM filtering against the optimized
 * compiled/streaming implementation under identical conditions.
 * @author vaishnav
 */
final class LegacyToolsOutputFiltersApplier {

   private final ObjectMapper jsonMapper;
   private final ObjectMapper yamlMapper;
   private final List<ArtifactEntry> filterArtifacts;
   private final JsonNode cachedFiltersNode;

   LegacyToolsOutputFiltersApplier(ObjectMapper jsonMapper, ObjectMapper yamlMapper,
                                   List<ArtifactEntry> filterArtifacts, String filtersYaml) throws IOException {
      this.jsonMapper = jsonMapper;
      this.yamlMapper = yamlMapper;
      this.filterArtifacts = filterArtifacts;
      this.cachedFiltersNode = yamlMapper.readTree(filtersYaml).get("filters");
   }

   String applyFilter(String toolName, String responseContent) throws IOException {
      ObjectNode merged = yamlMapper.createObjectNode();
      for (ArtifactEntry artifact : filterArtifacts) {
         if (ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS.equals(artifact.type())) {
            Iterator<String> tools = cachedFiltersNode.fieldNames();
            while (tools.hasNext()) {
               String tool = tools.next();
               if (!merged.has(tool)) {
                  merged.set(tool, cachedFiltersNode.get(tool));
               }
            }
         }
      }
      JsonNode filterNode = merged.get(toolName);
      JsonNode responseNode = jsonMapper.readTree(responseContent);
      JsonNode retainNode = filterNode.get("jsonRetain");
      if (retainNode != null && retainNode.isArray()) {
         Set<String> retainPaths = new HashSet<>();
         for (JsonNode pathNode : retainNode) {
            retainPaths.add(pathNode.asText());
         }
         ObjectNode result = jsonMapper.createObjectNode();
         for (String path : retainPaths) {
            String[] segments = path.substring(1).split("/");
            copyPath(responseNode, result, segments, 0);
         }
         responseNode = result;
      }
      JsonNode patchesNode = filterNode.get("jsonPatches");
      if (patchesNode != null && patchesNode.isArray()) {
         responseNode = JsonPatch.apply(patchesNode, responseNode);
      }
      if (filterNode.get("compact") != null && filterNode.get("compact").asBoolean()) {
         prune(responseNode);
      }
      String result = jsonMapper.writeValueAsString(responseNode);
      if (filterNode.get("convertToToon") != null && filterNode.get("convertToToon").asBoolean()) {
         result = JToon.encodeJson(result);
      }
      return result;
   }

   private void copyPath(JsonNode source, ObjectNode result, String[] segments, int index) {
      if (source == null || index >= segments.length) {
         return;
      }
      String segment = segments[index];
      JsonNode child = source.get(segment);
      if (child == null) {
         return;
      }
      if (index == segments.length - 1) {
         result.set(segment, child.deepCopy());
      } else if (child.isObject()) {
         ObjectNode nested = result.has(segment) && result.get(segment).isObject()
               ? (ObjectNode) result.get(segment) : jsonMapper.createObjectNode();
         copyPath(child, nested, segments, index + 1);
         result.set(segment, nested);
      } else if (child.isArray()) {
         int arrayIndex = -1;
         boolean isIndex = false;
         if (index + 1 < segments.length) {
            try {
               arrayIndex = Integer.parseInt(segments[index + 1]);
               if (arrayIndex >= 0 && arrayIndex < child.size()) {
                  isIndex = true;
               }
            } catch (NumberFormatException ignored) {
               // Legacy path threw and caught on every non-index array traversal.
            }
         }
         ArrayNode arrayResult = jsonMapper.createArrayNode();
         if (isIndex) {
            JsonNode element = child.get(arrayIndex);
            if (element.isObject()) {
               ObjectNode elementResult = jsonMapper.createObjectNode();
               copyPath(element, elementResult, segments, index + 2);
               arrayResult.add(elementResult);
            } else {
               arrayResult.add(element);
            }
         } else {
            for (JsonNode element : child) {
               if (element.isObject()) {
                  ObjectNode elementResult = jsonMapper.createObjectNode();
                  copyPath(element, elementResult, segments, index + 1);
                  arrayResult.add(elementResult);
               } else {
                  arrayResult.add(element);
               }
            }
         }
         result.set(segment, arrayResult);
      }
   }

   private static void prune(JsonNode node) {
      if (node.isObject()) {
         Iterator<Map.Entry<String, JsonNode>> fields = ((ObjectNode) node).fields();
         while (fields.hasNext()) {
            JsonNode child = fields.next().getValue();
            if (child.isContainerNode()) {
               prune(child);
            }
            if (child.isNull() || (child.isTextual() && child.asText().isEmpty())
                  || (child.isArray() && child.isEmpty()) || (child.isObject() && child.isEmpty())) {
               fields.remove();
            }
         }
      } else if (node.isArray()) {
         Iterator<JsonNode> elements = ((ArrayNode) node).elements();
         while (elements.hasNext()) {
            JsonNode element = elements.next();
            if (element.isContainerNode()) {
               prune(element);
            }
            if (element.isNull() || (element.isTextual() && element.asText().isEmpty())
                  || (element.isArray() && element.isEmpty()) || (element.isObject() && element.isEmpty())) {
               elements.remove();
            }
         }
      }
   }
}

