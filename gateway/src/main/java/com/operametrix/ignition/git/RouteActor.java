package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;

/**
 * Who a route request acts as: the name that owns credentials and shows in the Logs and audit.
 * On 8.3 the platform's own actor, which is the user name. The Ignition 2027 build has its own copy
 * (gateway/src/2027), because 2027 qualifies the actor with its identity provider.
 */
final class RouteActor {
    private RouteActor() {
    }

    static String of(RequestContext req) {
        return req.getActor();
    }
}
