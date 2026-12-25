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
package com.yorel.muxon.db.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.util.UUID;

/** A directory group a user was in when Muxon last asked the identity provider. */
@Entity
@Table(name = "idp_user_groups")
@IdClass(IdpUserGroupEntity.Key.class)
public class IdpUserGroupEntity {

  public record Key(UUID idpUserId, String groupName) implements Serializable {}

  @Id
  @Column(name = "idp_user_id")
  private UUID idpUserId;

  @Id
  @Column(name = "group_name")
  private String groupName;

  public IdpUserGroupEntity() {}

  public IdpUserGroupEntity(UUID idpUserId, String groupName) {
    this.idpUserId = idpUserId;
    this.groupName = groupName;
  }

  public UUID getIdpUserId() {
    return idpUserId;
  }

  public String getGroupName() {
    return groupName;
  }
}
