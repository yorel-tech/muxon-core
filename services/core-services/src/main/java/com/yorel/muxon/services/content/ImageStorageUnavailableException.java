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
package com.yorel.muxon.services.content;

import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The folder of uploaded images, which can be a share of another server, does not work. */
class ImageStorageUnavailableException extends ResponseStatusException {

  ImageStorageUnavailableException(IOException cause) {
    super(
        HttpStatus.SERVICE_UNAVAILABLE,
        "The image storage of Muxon does not work at the moment ("
            + cause.getMessage()
            + "). Try again later, or ask an administrator to check it.",
        cause);
  }
}
