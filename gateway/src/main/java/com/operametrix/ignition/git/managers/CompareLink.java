package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.URIish;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The host's "open a pull request" page for a pushed branch, built from the remote URL alone: no
 * token, nothing stored, nothing sent. The title and description are only prefilled where the host
 * takes them in the query string.
 */
public final class CompareLink {

    /** A link to open, or null url with the reason there is none. */
    public record Link(String url, String host, String reason) {}

    private static final int MAX_COMMITS = 50;
    // Hosts and proxies refuse very long request lines; the body is cut well short of that.
    private static final int MAX_BODY = 4000;

    private CompareLink() {}

    /**
     * @param remoteUri  origin's URL (https, ssh or scp-like)
     * @param githubHosts GitHub Enterprise hosts the policy lists
     * @param base       default branch name, without the remote prefix
     */
    public static Link build(String remoteUri, List<String> githubHosts, String base, String branch,
                             String title, String body) {
        URIish u;
        try {
            u = new URIish(remoteUri.trim());
        } catch (Exception e) {
            return new Link(null, "", "The remote URL cannot be read.");
        }
        String host = u.getHost() == null ? "" : PullRequests.canonicalHost(u.getHost());
        String path = u.getPath() == null ? "" : u.getPath().replaceAll("^/+", "").replaceAll("\\.git$", "")
                .replaceAll("/+$", "");
        String[] parts = path.isEmpty() ? new String[0] : path.split("/");
        if (host.isEmpty() || parts.length < 2) {
            return new Link(null, host, "The remote URL has no owner and repository.");
        }
        String site = "https://" + host + "/" + path;
        if (host.equals("github.com") || githubHosts.stream().anyMatch(h -> PolicyGate.hostMatches(h, host))) {
            return new Link(site + "/compare/" + segs(base) + "..." + segs(branch) + "?expand=1&title=" + enc(title)
                    + "&body=" + enc(body), host, null);
        }
        if (host.equals("gitlab.com")) {
            return new Link(site + "/-/merge_requests/new?merge_request%5Bsource_branch%5D=" + enc(branch)
                    + "&merge_request%5Btarget_branch%5D=" + enc(base)
                    + "&merge_request%5Btitle%5D=" + enc(title)
                    + "&merge_request%5Bdescription%5D=" + enc(body), host, null);
        }
        if (host.equals("bitbucket.org") && parts.length == 2) {
            // Bitbucket Cloud takes the branches only.
            return new Link(site + "/pull-requests/new?source=" + enc(branch) + "&dest=" + enc(base), host, null);
        }
        return new Link(null, host, host + " is not a host that opens a pull request from a link (GitHub, GitLab,"
                + " Bitbucket Cloud; list a GitHub Enterprise host in the policy).");
    }

    /** Subjects of the commits on {@code branchTip} that {@code baseTip} lacks, newest first. */
    public static List<String> subjects(Repository repo, ObjectId branchTip, ObjectId baseTip) throws IOException {
        List<String> out = new ArrayList<>();
        try (RevWalk w = new RevWalk(repo)) {
            w.markStart(w.parseCommit(branchTip));
            w.markUninteresting(w.parseCommit(baseTip));
            for (RevCommit c : w) {
                if (c.getParentCount() > 1) {
                    continue;
                }
                out.add(c.getShortMessage());
                if (out.size() >= MAX_COMMITS) {
                    break;
                }
            }
        }
        return out;
    }

    /** One line per commit, cut at a length a host will take in a URL. */
    public static String bodyOf(List<String> subjects) {
        StringBuilder b = new StringBuilder();
        for (String s : subjects) {
            String line = "- " + s + "\n";
            if (b.length() + line.length() > MAX_BODY) {
                break;
            }
            b.append(line);
        }
        return b.toString().trim();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A branch name in a path: slashes stay, the rest is encoded. */
    private static String segs(String s) {
        String[] p = s.split("/");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < p.length; i++) {
            b.append(i > 0 ? "/" : "").append(enc(p[i]));
        }
        return b.toString();
    }
}
