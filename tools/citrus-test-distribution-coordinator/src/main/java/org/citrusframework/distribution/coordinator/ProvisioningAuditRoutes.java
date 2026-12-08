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

package org.citrusframework.distribution.coordinator;

import io.vertx.ext.web.Router;
import org.citrusframework.distribution.store.JdbcProvisioningAuditStore;

record ProvisioningAuditRoutes(DistributionCoordinatorVerticle http, JdbcProvisioningAuditStore audit) {
    void mount(Router router) {
        String operations = "/api/v1/provisioning/audit";
        router.get(operations).handler(ctx -> http.respond(ctx, 200, () ->
                audit.operations(ctx.request().getParam("poolId"), ctx.request().getParam("sessionId"),
                        ctx.request().getParam("outcome"), ctx.request().getParam("requestId"), ctx.request().getParam("q"), ctx.request().getParam("operationOutcome"),
                        Integer.parseInt(ctx.request().getParam("offset", "0")),
                        Integer.parseInt(ctx.request().getParam("limit", "50")))));
        router.get(operations + "/:operationId/reservations").handler(ctx -> http.respond(ctx, 200, () ->
                audit.reservations(ctx.pathParam("operationId"), Integer.parseInt(ctx.request().getParam("offset", "0")),
                        ctx.request().getParam("limit") == null ? null : Integer.valueOf(ctx.request().getParam("limit")))));
        router.get(operations + "/:operationId").handler(ctx -> http.respond(ctx, 200, () ->
                audit.events(ctx.pathParam("operationId"), Long.parseLong(ctx.request().getParam("after", "0")),
                        Integer.parseInt(ctx.request().getParam("limit", "100")), ctx.request().getParam("reservationId"),
                        ctx.request().getParam("outcome"))));
    }
}
