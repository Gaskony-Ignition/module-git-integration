package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonElement;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import org.eclipse.jgit.transport.URIish;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pull request state for the Branches tab, asked of GitHub's REST API (github.com or a GitHub
 * Enterprise host the Git policy lists). It is read-only and best effort: any failure comes back as
 * a message to show, never an exception, and the rest of the page does not depend on it. The module
 * has no support for other hosts' merge requests.
 */
public final class PullRequests {

    /** state: open | merged | closed. checks: passing | failing | pending | none (open only). */
    public record Pr(int number, String url, String title, String state, boolean draft, String base,
                     String checks) {}

    /** {@code error} set means no lookup was made or it failed; {@code byBranch} is then empty. */
    public record Result(String error, String repo, Map<String, Pr> byBranch) {}

    private record Cached(long at, Result result) {}

    private static final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private static final long TTL_MS = 60_000;
    private static final int NET_TIMEOUT = 10;
    private static final int MAX_CHECKED = 10;

    private PullRequests() {
    }

    /** {@code [host, "owner/repo"]} of a GitHub-style remote URL, or null when it has no owner/repo path. */
    public static String[] repoOf(String uri) {
        try {
            URIish u = new URIish(uri.trim());
            String host = u.getHost();
            String path = u.getPath();
            if (host == null || path == null) {
                return null;
            }
            path = path.replaceAll("^/+", "").replaceAll("\\.git$", "").replaceAll("/+$", "");
            String[] parts = path.split("/");
            return parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty()
                    ? new String[] {canonicalHost(host), parts[0] + "/" + parts[1]} : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The host's web name: GitHub's SSH-over-443 and GitLab's alternate SSH host are the same sites. */
    public static String canonicalHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return switch (h) {
            case "ssh.github.com" -> "github.com";
            case "altssh.gitlab.com" -> "gitlab.com";
            default -> h;
        };
    }

    /** The REST base for a host: api.github.com, or {@code https://host/api/v3} for a listed Enterprise host. */
    public static String apiBase(String host, List<String> githubHosts, String override) {
        if (override != null && !override.isBlank()) {
            return override.trim().replaceAll("/+$", "");
        }
        if ("github.com".equals(host)) {
            return "https://api.github.com";
        }
        for (String h : githubHosts) {
            if (PolicyGate.hostMatches(h, host)) {
                return "https://" + host + "/api/v3";
            }
        }
        return null;
    }

    /** Reduces a PR list to the newest PR per head branch of {@code repo} itself (forks are skipped). */
    static Map<String, Pr> summarise(JsonArray prs, String repo) {
        Map<String, Pr> out = new LinkedHashMap<>();
        for (JsonElement e : prs) {
            JsonObject p = e.getAsJsonObject();
            JsonObject head = p.getAsJsonObject("head");
            if (head == null || head.get("ref") == null || head.get("repo") == null || head.get("repo").isJsonNull()
                    || !repo.equalsIgnoreCase(head.getAsJsonObject("repo").get("full_name").getAsString())) {
                continue;
            }
            String ref = head.get("ref").getAsString();
            boolean merged = p.has("merged_at") && !p.get("merged_at").isJsonNull();
            String state = merged ? "merged" : "open".equals(p.get("state").getAsString()) ? "open" : "closed";
            // Newest first, so the first PR seen for a branch is the one to show; an open one beats an older merged one.
            Pr have = out.get(ref);
            if (have != null && !("open".equals(state) && !"open".equals(have.state()))) {
                continue;
            }
            out.put(ref, new Pr(p.get("number").getAsInt(), webUrl(p.get("html_url").getAsString()),
                    p.get("title").getAsString(), state, p.has("draft") && p.get("draft").getAsBoolean(),
                    p.getAsJsonObject("base").get("ref").getAsString(), "none"));
        }
        return out;
    }

    /** A link the page may open: http(s) only, whatever the API sent. */
    static String webUrl(String url) {
        return url != null && url.toLowerCase(Locale.ROOT).matches("https?://.*") ? url : "";
    }

    /** Folds check runs and commit statuses into one word. */
    static String fold(JsonObject checkRuns, JsonObject status) {
        boolean any = false;
        boolean pending = false;
        if (checkRuns != null && checkRuns.has("check_runs")) {
            for (JsonElement e : checkRuns.getAsJsonArray("check_runs")) {
                JsonObject r = e.getAsJsonObject();
                any = true;
                String concl = r.has("conclusion") && !r.get("conclusion").isJsonNull()
                        ? r.get("conclusion").getAsString() : null;
                if (concl == null) {
                    pending = true;
                } else if (List.of("failure", "timed_out", "cancelled", "action_required", "startup_failure")
                        .contains(concl)) {
                    return "failing";
                }
            }
        }
        if (status != null && status.has("statuses") && status.getAsJsonArray("statuses").size() > 0) {
            any = true;
            String s = status.get("state").getAsString();
            if ("failure".equals(s) || "error".equals(s)) {
                return "failing";
            }
            pending |= "pending".equals(s);
        }
        return !any ? "none" : pending ? "pending" : "passing";
    }

    /**
     * @param token a credential's password, sent to the API host only after the remote's host was
     *              checked against the policy (the caller does that)
     */
    public static Result lookup(String remoteUri, String token, String provider, String apiOverride,
                                List<String> githubHosts) {
        if (!"github".equals(provider)) {
            return new Result("Pull request state is not supported for provider '" + provider
                    + "' yet (GitHub and GitHub Enterprise only).", "", Map.of());
        }
        String[] repo = repoOf(remoteUri);
        if (repo == null) {
            return new Result("Pull request state needs a remote with an owner and repository in its URL.", "", Map.of());
        }
        String base = apiBase(repo[0], githubHosts, apiOverride);
        if (base == null) {
            return new Result("Pull request state unavailable: " + repo[0] + " is not github.com. Set the API base URL"
                    + " (a GitHub Enterprise server's is https://<host>/api/v3).", repo[1], Map.of());
        }
        if (token == null || token.isBlank()) {
            return new Result("Pull request state unavailable: add a token. Create an HTTPS credential on the"
                    + " Credentials tab (a fine-grained token limited to this repository, read-only Pull requests"
                    + " and Commit statuses/Checks) and pick it here.", repo[1], Map.of());
        }
        String key = base + "|" + repo[1] + "|" + Integer.toHexString(token.hashCode());
        Cached c = cache.get(key);
        if (c != null && System.currentTimeMillis() - c.at() < TTL_MS) {
            return c.result();
        }
        Result r;
        try {
            HttpResponse<String> resp = get(base + "/repos/" + repo[1]
                    + "/pulls?state=all&sort=updated&direction=desc&per_page=100", token);
            if (resp.statusCode() != 200) {
                r = new Result(failure(resp), repo[1], Map.of());
            } else {
                Map<String, Pr> prs = summarise(new Gson().fromJson(resp.body(), JsonArray.class), repo[1]);
                Map<String, Pr> withChecks = new LinkedHashMap<>();
                int checked = 0;
                for (Map.Entry<String, Pr> e : prs.entrySet()) {
                    Pr p = e.getValue();
                    if ("open".equals(p.state()) && checked++ < MAX_CHECKED) {
                        p = new Pr(p.number(), p.url(), p.title(), p.state(), p.draft(), p.base(),
                                checksFor(base, repo[1], e.getKey(), token));
                    }
                    withChecks.put(e.getKey(), p);
                }
                r = new Result(null, repo[1], withChecks);
            }
        } catch (Exception e) {
            r = new Result("Could not ask GitHub: " + (e.getMessage() == null ? e.toString() : e.getMessage()),
                    repo[1], Map.of());
        }
        cache.put(key, new Cached(System.currentTimeMillis(), r));
        return r;
    }

    /**
     * Whether the host reports {@code branch} protected (GitHub's {@code protected} flag), or null when it
     * could not be asked: no token, not GitHub, no access, or the network failed.
     */
    public static Boolean branchProtected(String remoteUri, String token, String apiOverride,
                                          List<String> githubHosts, String branch) {
        String[] repo = repoOf(remoteUri);
        String base = repo == null ? null : apiBase(repo[0], githubHosts, apiOverride);
        if (base == null || token == null || token.isBlank()) {
            return null;
        }
        try {
            HttpResponse<String> resp = get(base + "/repos/" + repo[1] + "/branches/"
                    + java.net.URLEncoder.encode(branch, java.nio.charset.StandardCharsets.UTF_8)
                            .replace("+", "%20").replace("%2F", "/"), token);
            if (resp.statusCode() != 200) {
                return null;
            }
            JsonObject b = new Gson().fromJson(resp.body(), JsonObject.class);
            return b != null && b.has("protected") && !b.get("protected").isJsonNull()
                    ? b.get("protected").getAsBoolean() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String checksFor(String base, String repo, String branch, String token) {
        try {
            String ref = java.net.URLEncoder.encode(branch, java.nio.charset.StandardCharsets.UTF_8);
            HttpResponse<String> runs = get(base + "/repos/" + repo + "/commits/" + ref
                    + "/check-runs?per_page=100", token);
            HttpResponse<String> st = get(base + "/repos/" + repo + "/commits/" + ref + "/status", token);
            if (runs.statusCode() != 200 && st.statusCode() != 200) {
                return "none";
            }
            return fold(runs.statusCode() == 200 ? new Gson().fromJson(runs.body(), JsonObject.class) : null,
                    st.statusCode() == 200 ? new Gson().fromJson(st.body(), JsonObject.class) : null);
        } catch (Exception e) {
            return "none";
        }
    }

    private static String failure(HttpResponse<String> resp) {
        int code = resp.statusCode();
        // GitHub names the organisation's SSO authorisation page in this header.
        String sso = resp.headers().firstValue("x-github-sso").orElse(null);
        if (sso != null) {
            String url = sso.contains("url=") ? sso.substring(sso.indexOf("url=") + 4).trim() : "";
            return "This token is not authorised for the organisation's SAML SSO. Open the token's page on GitHub"
                    + " and press Configure SSO > Authorize" + (url.isEmpty() ? "." : " (" + url + ").");
        }
        return switch (code) {
            case 401 -> "The token was rejected: it has expired or been revoked. Create a new one.";
            case 403 -> "GitHub refused the request: the token is missing read access to Pull requests"
                    + " (and Commit statuses/Checks) on this repository, or the rate limit is used up.";
            case 404 -> "GitHub could not find the repository with this token: it has no access to it, or the"
                    + " API base URL is wrong.";
            default -> "GitHub answered " + code + ".";
        };
    }

    private static HttpResponse<String> get(String url, String token) throws Exception {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(NET_TIMEOUT)).build()
                .send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(NET_TIMEOUT + 5))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "ignition-git-module").GET().build(),
                        HttpResponse.BodyHandlers.ofString());
    }
}
