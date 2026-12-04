/*
 * Copyright the original author or authors.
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

package org.citrusframework.distribution.model;

/** Strict placement acknowledgement. No ownership credential is returned in a readable session snapshot. */
public record ManagedSessionReceipt(String poolId, long configurationRevision, long ownershipGeneration,
                                    String prewarmReservationId, WorkerStartupState startupState,
                                    long startupChangedAt, Long registrationDeadline, String failureReason,
                                    long eventHighWaterMark) {
}
