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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Keeps the certificate in the PostgreSQL database of the plugin, for plugins without a folder that
 * survives. Several copies of a plugin can share it: each goes on with the certificate that it has.
 */
public final class DatabaseIdentityStore implements IdentityStore {

  private static final String CREATE =
      "CREATE TABLE IF NOT EXISTS muxon_certificate (id INTEGER PRIMARY KEY CHECK (id = 1),"
          + " certificate TEXT NOT NULL, private_key TEXT NOT NULL, authority TEXT NOT NULL)";

  private final DataSource database;

  public DatabaseIdentityStore(DataSource database) {
    this.database = database;
  }

  @Override
  public Optional<PluginIdentity> load() {
    try (Connection connection = database.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute(CREATE);
      try (ResultSet row =
          statement.executeQuery(
              "SELECT certificate, private_key, authority FROM muxon_certificate")) {
        return row.next()
            ? Optional.of(
                PluginIdentity.fromPem(row.getString(1), row.getString(2), row.getString(3)))
            : Optional.empty();
      }
    } catch (SQLException e) {
      throw new IllegalStateException("The certificate cannot be read from the database", e);
    }
  }

  @Override
  public void save(PluginIdentity identity) {
    try (Connection connection = database.getConnection();
        Statement create = connection.createStatement();
        PreparedStatement save =
            connection.prepareStatement(
                "INSERT INTO muxon_certificate (id, certificate, private_key, authority)"
                    + " VALUES (1, ?, ?, ?) ON CONFLICT (id) DO UPDATE"
                    + " SET certificate = EXCLUDED.certificate,"
                    + " private_key = EXCLUDED.private_key, authority = EXCLUDED.authority")) {
      create.execute(CREATE);
      save.setString(1, PluginCertificates.pem(identity.certificate()));
      save.setString(2, PluginCertificates.pem(identity.privateKey()));
      save.setString(3, PluginCertificates.pem(identity.authority()));
      save.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException("The certificate cannot be written to the database", e);
    }
  }
}
