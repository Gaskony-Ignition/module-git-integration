package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.inductiveautomation.ignition.gateway.web.session.WebUiSession;

/**
 * The Ignition 2027 build's copy. 2027's request actor is qualified by its identity provider
 * ("idp:default:/usr:admin"), while the signed-in user's name is "admin": a credential saved under
 * one was never found under the other. The page user's name is used where there is one, as on 8.3.
 */
final class RouteActor {
    private RouteActor() {
    }

    static String of(RequestContext req) {
        return WebUiSession.find(req)
                .flatMap(s -> s.getUserContext().getWebAuthUser())
                .map(u -> u.getUserName())
                .orElse(req.getActor());
    }
}
