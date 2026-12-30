package com.operametrix.ignition.git;

import com.operametrix.ignition.git.managers.Refusal;
import com.operametrix.ignition.git.managers.PolicyGate;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.SafePaths;
import com.operametrix.ignition.git.managers.PullGuard;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.gateway.model.AbstractGatewayModuleHook;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** State and helpers shared by the Versioning page's route classes under {@link GatewayHook}. */
public abstract class GatewayRouteBase extends AbstractGatewayModuleHook {

    final Logger logger = LoggerFactory.getLogger(getClass());

    GatewayScriptModule scriptModule;

    String error(HttpServletResponse resp, Exception e) {
        if (e instanceof PolicyGate.Refused) {
            // Expected, and already worded for the reader: no stack trace in the gateway log.
            logger.info("Refused by the Git policy: {}", e.getMessage());
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
        } else if (e instanceof SecurityException) {
            logger.info("Refused: {}", e.getMessage());
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
        } else if (e instanceof Refusal) {
            logger.info("Refused: {}", e.getMessage());
            resp.setStatus(HttpServletResponse.SC_CONFLICT);
        } else if (e instanceof IllegalArgumentException) {
            // A request the gateway cannot act on (an unknown mode or record type): the caller's.
            logger.warn("Config-versioning route refused a request", e);
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        } else {
            logger.error("Config-versioning route error", e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
        JsonObject o = new JsonObject();
        // The page names repository paths, never where the gateway is installed; the log has both.
        String m = SafePaths.redact(e.getMessage() == null ? e.toString() : e.getMessage(),
                GitManager.getDataFolderPath());
        // A raw JGit failure in plain words, the original kept for the page's console.
        String plain = m.contains(PullGuard.DETAILS) ? null : PullGuard.plainOrNull(e);
        o.addProperty("error", plain == null ? m : plain + PullGuard.DETAILS + m);
        if (e instanceof Refusal rf && !rf.conflicts().isEmpty()) {
            JsonArray conflicts = new JsonArray();
            rf.conflicts().forEach(conflicts::add);
            o.add("conflicts", conflicts);
        }
        return o.toString();
    }
}
