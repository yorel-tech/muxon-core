/*
 * Copyright 2026 Yorel.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.yorel.muxon.providers.proxmox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Finds and deletes the copies of content library items that {@link ProxmoxStorageUploader} made.
 *
 * <p>The storages themselves are searched, because the library's rows are gone by the time this
 * runs, and the storage class it was published with may have changed since. A file only matches if
 * its name starts with the library's and the item's IDs, so files Muxon did not upload are safe.
 */
public final class ProxmoxLibraryCopies {

  /** The content types that library items are uploaded as. */
  private static final Set<String> UPLOADED_CONTENT = Set.of("iso", "vztmpl", "import", "snippets");

  private static final Duration DELETE_TIMEOUT = Duration.ofMinutes(5);

  private final ProxmoxApiClient client;
  private final ProxmoxTaskPoller tasks;

  /**
   * @param deleted number of files deleted
   * @param skippedStorages {@code node/storage} of storages that are not active, so not searched
   * @param problems what could not be searched or deleted
   */
  public record Result(int deleted, List<String> skippedStorages, List<String> problems) {}

  ProxmoxLibraryCopies(ProxmoxApiClient client) {
    this.client = client;
    this.tasks = new ProxmoxTaskPoller(client);
  }

  public static ProxmoxLibraryCopies connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxLibraryCopies(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /** Deletes every copy of the items. A node or file that fails does not stop the others. */
  public Result delete(UUID libraryId, Collection<UUID> itemIds) {
    List<String> prefixes =
        itemIds.stream()
            .map(itemId -> ProxmoxStorageUploader.muxonUploadPrefix(libraryId, itemId))
            .toList();
    Search search = new Search(prefixes);
    for (JsonNode node : client.get("/nodes")) {
      String name = node.path("node").asString("");
      if ("online".equals(node.path("status").asString(""))) {
        search.node(name);
      } else {
        search.problems.add("node " + name + " is not online");
      }
    }
    return new Result(search.deleted, search.skippedStorages, search.problems);
  }

  private final class Search {

    private final List<String> prefixes;
    private final Set<String> sharedDone = new HashSet<>();
    private final List<String> skippedStorages = new ArrayList<>();
    private final List<String> problems = new ArrayList<>();
    private int deleted;

    Search(List<String> prefixes) {
      this.prefixes = prefixes;
    }

    void node(String node) {
      JsonNode storages;
      try {
        storages = client.get(nodePath(node) + "/storage?enabled=1");
      } catch (RuntimeException e) {
        problems.add("node " + node + ": " + e.getMessage());
        return;
      }
      for (JsonNode storage : storages) {
        String name = storage.path("storage").asString("");
        if (!holdsUploads(storage) || sharedDone.contains(name)) {
          continue;
        }
        if (storage.path("active").asInt(0) != 1) {
          skippedStorages.add(node + "/" + name);
          continue;
        }
        if (storage.path("shared").asInt(0) == 1) {
          sharedDone.add(name);
        }
        storage(node, name);
      }
    }

    private void storage(String node, String storage) {
      String contentPath =
          nodePath(node) + "/storage/" + ProxmoxApiClient.encodeSegment(storage) + "/content";
      JsonNode volumes;
      try {
        volumes = client.get(contentPath);
      } catch (RuntimeException e) {
        problems.add("storage " + storage + " on node " + node + ": " + e.getMessage());
        return;
      }
      for (JsonNode volume : volumes) {
        String volumeId = volume.path("volid").asString("");
        if (!UPLOADED_CONTENT.contains(volume.path("content").asString("")) || !isCopy(volumeId)) {
          continue;
        }
        try {
          deleteVolume(node, contentPath, volumeId);
          deleted++;
        } catch (RuntimeException e) {
          problems.add(volumeId + " on node " + node + ": " + e.getMessage());
        }
      }
    }

    private void deleteVolume(String node, String contentPath, String volumeId) {
      JsonNode task = client.delete(contentPath + "/" + ProxmoxApiClient.encodeSegment(volumeId));
      String upid = task.asString("");
      if (upid.startsWith("UPID:")) {
        tasks.awaitOrThrow(ProxmoxStorageUploader.taskNode(upid, node), upid, DELETE_TIMEOUT);
      }
    }

    private boolean isCopy(String volumeId) {
      String fileName = volumeId.substring(volumeId.lastIndexOf('/') + 1);
      return prefixes.stream().anyMatch(fileName::startsWith);
    }
  }

  private static boolean holdsUploads(JsonNode storage) {
    for (String type : storage.path("content").asString("").split(",")) {
      if (UPLOADED_CONTENT.contains(type.trim())) {
        return true;
      }
    }
    return false;
  }

  private static String nodePath(String node) {
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node);
  }
}
