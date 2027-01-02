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
package com.yorel.muxon.sample;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;

/** The data of the plugin, in its own database, or in memory without one. */
class Items {

  record Item(String id, String tenantId, String text) {}

  private final DataSource database;
  private final List<Item> memory = new CopyOnWriteArrayList<>();

  Items(DataSource database) {
    this.database = database;
    if (database != null) {
      try (Connection connection = database.getConnection();
          Statement statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS items"
                + " (id TEXT PRIMARY KEY, tenant_id TEXT NOT NULL, text TEXT NOT NULL)");
      } catch (SQLException e) {
        throw new IllegalStateException("The database of the plugin cannot be used", e);
      }
    }
  }

  Item add(String tenantId, String text) {
    Item item = new Item(UUID.randomUUID().toString(), tenantId, text);
    if (database == null) {
      memory.add(item);
      return item;
    }
    try (Connection connection = database.getConnection();
        PreparedStatement insert =
            connection.prepareStatement(
                "INSERT INTO items (id, tenant_id, text) VALUES (?, ?, ?)")) {
      insert.setString(1, item.id());
      insert.setString(2, tenantId);
      insert.setString(3, text);
      insert.executeUpdate();
      return item;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  List<Item> all() {
    if (database == null) {
      return List.copyOf(memory);
    }
    try (Connection connection = database.getConnection();
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT id, tenant_id, text FROM items ORDER BY id")) {
      List<Item> items = new ArrayList<>();
      while (rows.next()) {
        items.add(new Item(rows.getString(1), rows.getString(2), rows.getString(3)));
      }
      return items;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  List<Item> of(String tenantId) {
    return all().stream().filter(item -> item.tenantId().equals(tenantId)).toList();
  }
}
