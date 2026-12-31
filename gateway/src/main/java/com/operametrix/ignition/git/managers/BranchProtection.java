package com.operametrix.ignition.git.managers;

import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import com.operametrix.ignition.git.records.GitPolicyRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Which branches the remote host will not take a direct push to. It is never configured here: a
 * setting would be a second copy of the host's, and a versioned one could be changed by a Pull. The
 * host is asked (GitHub's {@code protected} flag, with the Pull request status credential), and a
 * push the host refuses for that reason is remembered on this gateway alone, in {@code .git}.
 */
public final class BranchProtection {

    private static final Logger logger = LoggerFactory.getLogger(BranchProtection.class);
    private static final String LEARNED_FILE = "git-module-protected.json";
    private static final long HOST_TTL_MS = 60_000;
    private static final long LEARNED_MS = 7L * 24 * 3600 * 1000;
    // GitHub: "protected branch hook declined", GH006, GH013. A bare "hook declined" is not enough: a
    // size limit or secret scan says that too, and would park this gateway's changes for a week.
    private static final Pattern REFUSAL = Pattern.compile("(?i)protected branch|GH006|GH013|rule violation");
    private static final long FIRST_ASK_WAIT_MS = 3_000;

    private record Seen(long at, boolean value) {}

    private static final Map<String, Seen> HOST_SAYS = new ConcurrentHashMap<>();
    /** The ask under way for a branch: a second caller that may wait, waits for the same answer. */
    private static final Map<String, java.util.concurrent.Future<?>> ASKING = new ConcurrentHashMap<>();
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "git-branch-protection");
        t.setDaemon(true);
        return t;
    });

    private BranchProtection() {
    }

    /** The remote, and the token to ask its API with (null when it may not be, or there is none). */
    public record Host(String uri, String token, String blocked) {}

    public static Host host(GitConfigRemoteRecord remote) {
        String uri = remote.getUri();
        try {
            PolicyGate.checkHost(uri);
            ConfigSync.PrLookup set = ConfigSync.prLookup();
            if (!set.apiBase().isBlank()) {
                PolicyGate.checkHost(set.apiBase());
            }
            // The chosen credential, else the remote's own when it is HTTPS; never an SSH key.
            GitUserHttpsCredentialRecord cred = null;
            if (set.credentialId() > 0) {
                cred = GitUserHttpsCredentialRecord.findById(set.credentialId());
            } else if (uri.toLowerCase().startsWith("http") && remote.getHttpsCredentialId() > 0) {
                cred = GitUserHttpsCredentialRecord.findById(remote.getHttpsCredentialId());
            }
            // The token is only sent to the API host its credential is bound to.
            String[] rp = PullRequests.repoOf(uri);
            String api = rp == null ? null
                    : PullRequests.apiBase(rp[0], GitPolicyRecord.get().gitHubHosts(), set.apiBase());
            // Judged on the API host alone: a credential bound to github.com must not follow an API base
            // someone pointed elsewhere just because the remote is on github.com. GitHub's API host is
            // api.github.com, the same site as the credential's github.com.
            String apiSite = api == null ? null : "https://api.github.com".equals(api) ? "https://github.com" : api;
            if (cred != null && apiSite != null && PolicyGate.credentialMismatch(cred.getHostPattern() == null ? "" : cred.getHostPattern(), apiSite) == null) {
                return new Host(uri, cred.getPassword(), null);
            }
            return new Host(uri, "", null);
        } catch (PolicyGate.Refused e) {
            return new Host(uri, "", e.getMessage());
        }
    }

    /**
     * Why a direct push to {@code branch} is not possible, or null when it is. Never waits for the
     * network: a stale or missing host answer is refreshed in the background.
     */
    public static String why(String branch) {
        if (branch == null || branch.isBlank()) {
            return null;
        }
        Long refused = learned().get(branch);
        if (refused != null && System.currentTimeMillis() - refused < LEARNED_MS) {
            return "the host refused a push to it";
        }
        Seen s = HOST_SAYS.get(branch);
        if (s == null) {
            // Never asked: an auto-commit straight after a restart must not land on a protected
            // branch, so wait a moment for the host's answer this once. Never while holding the
            // gateway repository's lock: every auto-commit and Designer on the gateway waits on it.
            // Callers there ask once before taking it; one that did not is told the branch is held
            // until the answer arrives, so nothing is committed onto a branch not yet known.
            if (Thread.holdsLock(DataDirGitManager.lock())) {
                ask(branch, false);
                return NOT_YET_KNOWN;
            }
            ask(branch, true);
            s = HOST_SAYS.get(branch);
        } else if (System.currentTimeMillis() - s.at() > HOST_TTL_MS) {
            ask(branch, false);
        }
        return s != null && s.value() ? "the host reports it protected" : null;
    }

    /** Why: asked under the lock, the host's first answer not in yet (it arrives in the background). */
    static final String NOT_YET_KNOWN = "the host has not said yet whether it protects it";

    public static boolean isProtected(String branch) {
        return why(branch) != null;
    }


    private static void ask(String branch, boolean wait) {
        java.util.concurrent.Future<?> f = ASKING.computeIfAbsent(branch, b -> POOL.submit(() -> {
            boolean answered = false;
            try {
                GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
                if (remote != null && "github".equals(ConfigSync.prLookup().provider())) {
                    Host h = host(remote);
                    if (h.blocked() == null) {
                        Boolean v = PullRequests.branchProtected(h.uri(), h.token(),
                                ConfigSync.prLookup().apiBase(), GitPolicyRecord.get().gitHubHosts(), branch);
                        if (v != null) {
                            HOST_SAYS.put(branch, new Seen(System.currentTimeMillis(), v));
                            answered = true;
                        }
                    }
                }
            } catch (Exception e) {
                logger.debug("Could not ask the host whether {} is protected", branch, e);
            } finally {
                // Not answered (no token, no access, offline): not protected as far as known, and not
                // asked again for a minute.
                if (!answered) {
                    HOST_SAYS.putIfAbsent(branch, new Seen(System.currentTimeMillis(), false));
                }
                // Waits for computeIfAbsent to have put this ask in, should it end that soon.
                ASKING.remove(branch);
            }
        }));
        if (wait) {
            try {
                f.get(FIRST_ASK_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                logger.debug("The host did not answer in time for {}", branch);
            }
        }
    }

    static boolean isRefusal(String message) {
        return message != null && REFUSAL.matcher(message).find();
    }

    /** A push of {@code branch} was refused with {@code message}: remember it if that is why. */
    public static void pushRefused(String branch, String message) {
        if (isRefusal(message)) {
            Map<String, Long> m = learned();
            m.put(branch, System.currentTimeMillis());
            save(m);
        }
    }

    /** A push of {@code branch} went through, so it is not protected against this gateway. */
    public static void pushed(String branch) {
        Map<String, Long> m = learned();
        if (m.remove(branch) != null) {
            save(m);
        }
        HOST_SAYS.remove(branch);
    }

    private static Path file() {
        return DataDirGitManager.dataDir().resolve(".git").resolve(LEARNED_FILE);
    }

    private static Map<String, Long> learned() {
        try {
            if (DataDirGitManager.isInitialized() && Files.exists(file())) {
                Map<String, Long> m = new com.google.gson.Gson().fromJson(Files.readString(file()),
                        new com.google.gson.reflect.TypeToken<Map<String, Long>>() { }.getType());
                return m == null ? new HashMap<>() : m;
            }
        } catch (Exception e) {
            logger.debug("Could not read the refused branches", e);
        }
        return new HashMap<>();
    }

    private static void save(Map<String, Long> m) {
        try {
            Files.writeString(file(), new com.google.gson.Gson().toJson(m));
        } catch (Exception e) {
            logger.warn("Could not remember the refused branches", e);
        }
    }
}
