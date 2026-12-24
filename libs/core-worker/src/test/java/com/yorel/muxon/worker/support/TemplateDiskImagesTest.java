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
package com.yorel.muxon.worker.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.db.model.ContentItemEntity;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TemplateDiskImagesTest {

  @Test
  void everyTemplateDiskHasAnImage() {
    assertEquals(
        List.of(
            "t/content-libraries/l/i/disks/disk-0.qcow2",
            "t/content-libraries/l/i/disks/disk-1.qcow2"),
        ContentItemResolution.templateDiskImagePaths(
            template(Map.of("spec", Map.of("disks", List.of(Map.of(), Map.of()))))));
  }

  @Test
  void templateWithoutADiskListHasOneImage() {
    assertEquals(
        List.of("t/content-libraries/l/i/disks/disk-0.qcow2"),
        ContentItemResolution.templateDiskImagePaths(template(null)));
  }

  private static ContentItemEntity template(Map<String, Object> spec) {
    ContentItemEntity item = new ContentItemEntity();
    item.setProviderRelativePath("t/content-libraries/l/i/template.json");
    item.setTemplateSpec(spec);
    return item;
  }
}
