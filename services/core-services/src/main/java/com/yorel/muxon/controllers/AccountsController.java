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

import com.yorel.muxon.api.AccountsApi;
import com.yorel.muxon.api.model.Account;
import com.yorel.muxon.api.model.AccountCreate;
import com.yorel.muxon.api.model.AccountList;
import com.yorel.muxon.api.model.AccountPassword;
import com.yorel.muxon.api.model.AccountUpdate;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.AccountsService;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AccountsController implements AccountsApi {

  private final AccountsService accounts;

  public AccountsController(AccountsService accounts) {
    this.accounts = accounts;
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_READ)
  public ResponseEntity<AccountList> listAccounts(String q, Integer page, Integer perPage) {
    return ResponseEntity.ok(accounts.list(q, page, perPage));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<Account> createAccount(AccountCreate accountCreate) {
    return ResponseEntity.status(201).body(accounts.create(accountCreate));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<Account> updateAccount(UUID accountId, AccountUpdate accountUpdate) {
    return ResponseEntity.ok(accounts.update(accountId, accountUpdate));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<Void> deleteAccount(UUID accountId) {
    accounts.delete(accountId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<Void> resetAccountPassword(
      UUID accountId, AccountPassword accountPassword) {
    accounts.resetPassword(accountId, accountPassword);
    return ResponseEntity.noContent().build();
  }
}
