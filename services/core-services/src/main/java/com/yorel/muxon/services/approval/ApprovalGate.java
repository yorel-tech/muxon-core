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
package com.yorel.muxon.services.approval;

/**
 * Decides whether a change may be made now or must wait for a person to approve it. Core has no
 * such rules. An edition with rules provides a bean of this type.
 */
public interface ApprovalGate {

  /**
   * Called in the transaction that saves the change, after every other check. Returning lets the
   * change be saved. To hold it, throw an exception: the transaction then rolls back, so nothing of
   * the change remains.
   *
   * <p>Do not write what must outlast the rollback here, and do not open a second transaction. It
   * could wait for a lock that this one holds.
   */
  void admit(GovernedChange change);
}
