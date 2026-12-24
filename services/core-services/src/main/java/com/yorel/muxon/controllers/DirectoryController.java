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
package com.yorel.muxon.controllers;

import com.yorel.muxon.api.DirectoryApi;
import com.yorel.muxon.api.model.Directory;
import com.yorel.muxon.api.model.DirectoryGroupList;
import com.yorel.muxon.api.model.DirectorySettings;
import com.yorel.muxon.api.model.DirectoryTestResult;
import com.yorel.muxon.api.model.GroupMapping;
import com.yorel.muxon.api.model.GroupMappingCreate;
import com.yorel.muxon.api.model.GroupMappingList;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.DirectoryService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DirectoryController implements DirectoryApi {

  private final DirectoryService directory;

  public DirectoryController(DirectoryService directory) {
    this.directory = directory;
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<Directory> getDirectory() {
    return ResponseEntity.ok(directory.get());
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<Directory> saveDirectory(DirectorySettings directorySettings) {
    return ResponseEntity.ok(directory.save(directorySettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<Void> deleteDirectory() {
    directory.delete();
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<DirectoryTestResult> testDirectory(DirectorySettings directorySettings) {
    return ResponseEntity.ok(directory.test(directorySettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<Void> syncDirectory() {
    directory.sync();
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<DirectoryGroupList> listDirectoryGroups(String q) {
    return ResponseEntity.ok(directory.groups(q));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_READ)
  public ResponseEntity<GroupMappingList> listGroupMappings() {
    return ResponseEntity.ok(directory.mappings());
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<GroupMapping> createGroupMapping(GroupMappingCreate groupMappingCreate) {
    return ResponseEntity.status(201).body(directory.createMapping(groupMappingCreate));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<Void> deleteGroupMapping(UUID mappingId) {
    directory.deleteMapping(mappingId);
    return ResponseEntity.noContent().build();
  }
}
