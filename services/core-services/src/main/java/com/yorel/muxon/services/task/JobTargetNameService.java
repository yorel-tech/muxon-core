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
package com.yorel.muxon.services.task;

import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Looks up the display names of the resources that jobs act on. */
@Service
public class JobTargetNameService {

  private final VmRepository vmRepository;
  private final ProviderRepository providerRepository;
  private final ContentLibraryRepository contentLibraryRepository;
  private final ContentItemRepository contentItemRepository;

  public JobTargetNameService(
      VmRepository vmRepository,
      ProviderRepository providerRepository,
      ContentLibraryRepository contentLibraryRepository,
      ContentItemRepository contentItemRepository) {
    this.vmRepository = vmRepository;
    this.providerRepository = providerRepository;
    this.contentLibraryRepository = contentLibraryRepository;
    this.contentItemRepository = contentItemRepository;
  }

  /** Names by entity ID. Resources that no longer exist, or have no name lookup, are left out. */
  public Map<String, String> findNames(Collection<JobResponse> jobs) {
    Map<String, Set<UUID>> idsByType =
        jobs.stream()
            .collect(
                Collectors.groupingBy(
                    JobResponse::getEntityType,
                    Collectors.mapping(
                        job -> UUID.fromString(job.getEntityId()), Collectors.toSet())));

    Map<String, String> names = new HashMap<>();
    idsByType.forEach(
        (type, ids) -> {
          switch (type) {
            case "VM" -> {
              for (VmEntity vm : vmRepository.findAllById(ids)) {
                names.put(vm.getId().toString(), vm.getName());
              }
            }
            case "PROVIDER" -> {
              for (ProviderEntity provider : providerRepository.findAllById(ids)) {
                names.put(provider.getId().toString(), provider.getName());
              }
            }
            case "CONTENT_LIBRARY" -> {
              for (ContentLibraryEntity library : contentLibraryRepository.findAllById(ids)) {
                names.put(library.getId().toString(), library.getName());
              }
              // Jobs on a single content item use the same entity type with the item's ID.
              for (ContentItemEntity item : contentItemRepository.findAllById(ids)) {
                names.put(item.getId().toString(), item.getName());
              }
            }
            default -> {
              // No name lookup for this type.
            }
          }
        });
    return names;
  }
}
