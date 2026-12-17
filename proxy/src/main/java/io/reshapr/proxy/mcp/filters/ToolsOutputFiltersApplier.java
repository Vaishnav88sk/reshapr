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

import jakarta.annotation.Nullable;

import java.util.List;

/**
 * Applies output filters defined in a {@code ToolsOutputFilters} artifact to MCP tool call responses.
 * This slims down API payloads before they reach LLMs by retaining specific branches,
 * applying JSON Patch (RFC 6902) operations, compacting sparse values, or encoding to Toon format.
 * @author laurent
 */
public class ToolsOutputFiltersApplier extends AbstractOutputFiltersApplier {

   private static final String CACHE_KEYS_PREFIX = "tof-";

   /**
    * Creates a ToolsOutputFiltersApplier for the given service and attached artifacts.
    * @param service the service entry
    * @param attachedArtifacts the list of attached artifacts, or null if none
    * @param workCache the work cache to use for caching
    */
   public ToolsOutputFiltersApplier(ServiceEntry service, @Nullable List<ArtifactEntry> attachedArtifacts,
                                    WorkCache workCache) {
      super(service, attachedArtifacts, workCache, ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS, CACHE_KEYS_PREFIX);
   }

   /**
    * Returns whether the given attached artifacts include at least one {@code ToolsOutputFilters} artifact.
    */
   public static boolean hasFilterArtifact(@Nullable List<ArtifactEntry> attachedArtifacts) {
      return hasArtifactOfType(attachedArtifacts, ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS);
   }

   /**
    * Apply the output filter (if any) for the given tool name on the response content.
    * @param toolName the name of the tool that was called
    * @param responseContent the raw response content string
    * @return the filtered response content, or the original content if no filter applies
    */
   public String applyFilter(String toolName, String responseContent) {
      return applyFilterToString(toolName, responseContent);
   }
}
