/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.plugin.sdk;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;

/**
 * Keeps the certificate in a folder, as {@code tls.crt}, {@code tls.key} and {@code ca.crt}. Muxon
 * hands over the first certificate in the same form.
 */
public final class FolderIdentityStore implements IdentityStore {

  private static final String CERTIFICATE = "tls.crt";
  private static final String KEY = "tls.key";
  private static final String AUTHORITY = "ca.crt";

  private final Path folder;

  public FolderIdentityStore(Path folder) {
    this.folder = folder;
  }

  @Override
  public Optional<PluginIdentity> load() {
    if (!Files.exists(folder.resolve(CERTIFICATE)) || !Files.exists(folder.resolve(KEY))) {
      return Optional.empty();
    }
    try {
      PluginIdentity found =
          PluginIdentity.fromPem(
              Files.readString(folder.resolve(CERTIFICATE)),
              Files.readString(folder.resolve(KEY)),
              Files.readString(folder.resolve(AUTHORITY)));
      // The program may have been stopped between writing the two files.
      return found.keyFits() ? Optional.of(found) : Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("The certificate in " + folder + " cannot be read", e);
    }
  }

  @Override
  public void save(PluginIdentity identity) {
    try {
      Files.createDirectories(folder);
      write(AUTHORITY, PluginCertificates.pem(identity.authority()));
      write(KEY, PluginCertificates.pem(identity.privateKey()));
      write(CERTIFICATE, PluginCertificates.pem(identity.certificate()));
    } catch (IOException e) {
      throw new UncheckedIOException("The certificate cannot be written to " + folder, e);
    }
  }

  private void write(String name, String content) throws IOException {
    Path part = Files.createTempFile(folder, name, ".part");
    if (Files.getFileStore(part).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(part, PosixFilePermissions.fromString("rw-------"));
    }
    Files.writeString(part, content);
    Files.move(part, folder.resolve(name), StandardCopyOption.REPLACE_EXISTING);
  }
}
