package com.operametrix.ignition.git;

import static com.operametrix.ignition.git.GatewayHook.actor;
import static com.operametrix.ignition.git.GatewayHook.autoRenameMaster;
import static com.operametrix.ignition.git.GatewayHook.context;
import static com.operametrix.ignition.git.GatewayHook.deliveryOf;
import static com.operametrix.ignition.git.GatewayHook.optBool;
import static com.operametrix.ignition.git.GatewayHook.stringList;
import static com.operametrix.ignition.git.GatewayHook.webUser;
import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.records.GitConfigRemoteRecord;
import com.operametrix.ignition.git.records.GitPolicy;
import com.operametrix.ignition.git.records.GitPolicyRecord;
import com.operametrix.ignition.git.records.GitRunnerRecord;
import com.operametrix.ignition.git.records.ModeStore;
import com.operametrix.ignition.git.managers.PolicyGate;
import com.operametrix.ignition.git.records.GitSyncRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import com.operametrix.ignition.git.records.GitUserSshKeyRecord;
import com.operametrix.ignition.git.managers.ConfigAutoCommitter;
import com.operametrix.ignition.git.managers.ConfigSync;
import com.operametrix.ignition.git.managers.CredentialCheck;
import com.operametrix.ignition.git.managers.DataDirGitManager;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.ProjectLoad;
import com.inductiveautomation.ignition.common.gson.Gson;
import com.inductiveautomation.ignition.common.gson.JsonArray;
import com.inductiveautomation.ignition.common.gson.JsonElement;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.gson.JsonParser;
import com.inductiveautomation.ignition.gateway.secrets.ManagedSecretProvider;
import com.inductiveautomation.ignition.gateway.secrets.Plaintext;
import com.inductiveautomation.ignition.gateway.secrets.Secret;
import com.inductiveautomation.ignition.gateway.secrets.SecretConfig;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;

/** Handlers for remotes, credentials, secrets, deployment modes and the Git policy. */
public abstract class GatewayRemoteRoutes extends GatewayPageActionRoutes {

    Object handleGetRemote(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject o = new JsonObject();
            GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
            o.addProperty("configured", remote != null);
            o.addProperty("pruneMergedOnFetch", ConfigSync.pruneMergedOnFetch());
            if (remote != null) {
                o.addProperty("uri", remote.getUri());
                o.addProperty("branch", remote.getBranch());
                o.addProperty("from", remote.definedIn());
                o.add("defined", definedJson(GitConfigRemoteRecord.TYPE, null));
                // Secret prefill: mode + (referenced) provider/secret + (https) username. The
                // embedded secret itself is never returned — the drawer leaves it blank to keep it.
                SecretConfig secret = null;
                if (remote.getSshKeyId() > 0) {
                    GitUserSshKeyRecord key = GitUserSshKeyRecord.findById(remote.getSshKeyId());
                    if (key != null) {
                        secret = key.getSecret();
                    }
                } else if (remote.getHttpsCredentialId() > 0) {
                    GitUserHttpsCredentialRecord cred =
                            GitUserHttpsCredentialRecord.findById(remote.getHttpsCredentialId());
                    if (cred != null) {
                        secret = cred.getSecret();
                        o.addProperty("username", cred.getUserName());
                    }
                }
                boolean referenced = secret != null && secret.isReferenced();
                o.addProperty("secretMode", referenced ? "reference" : "inline");
                // Whether the remote has a credential at all (Set up versioning's third step).
                o.addProperty("credential", secret != null);
                // Which provider secret it names is for WRITE users only: POST /secret-ref.
                ConfigSync.Settings sync = ConfigSync.get();
                JsonObject delivery = new JsonObject();
                delivery.addProperty("mode", sync.mode());
                delivery.addProperty("branch", sync.branch());
                delivery.addProperty("intervalSeconds", sync.intervalSeconds());
                ConfigSync.LastRun last = ConfigSync.lastRun();
                if (last != null) {
                    JsonObject lr = new JsonObject();
                    lr.addProperty("time", last.time());
                    lr.addProperty("ok", last.ok());
                    lr.addProperty("message", last.message());
                    lr.addProperty("commit", last.commit());
                    delivery.add("last", lr);
                }
                o.add("delivery", delivery);
                // A saved URL or a mode change resolves the record to another repository: point
                // origin at it, dropping the old one's tracking refs, before anything compares with them.
                // Not while reading another mode's definition: its record is not the one in effect, and a
                // read must not repoint origin or rename a branch after it.
                boolean viewingOther = ModeStore.reading();
                if (!viewingOther) {
                    try {
                        DataDirGitManager.resyncOrigin();
                    } catch (RuntimeException e) {
                        logger.warn("Could not point origin at the config remote", e);
                    }
                }
                // Before the counts below, which a rename changes.
                String renameMaster = viewingOther ? null
                        : autoRenameMaster(GitManager.getDataFolderPath(), remote.getBranch(), null);
                // Unsynced-commit count for the header sync indicator.
                o.addProperty("ahead", DataDirGitManager.aheadCount());
                // Changes the gateway made that the auto-commit has not committed yet, or is holding.
                o.addProperty("pending", DataDirGitManager.getStatus().size());
                o.addProperty("autoCommitHeld", DataDirGitManager.autoCommitHeld());
                o.addProperty("commitInMs", ConfigAutoCommitter.commitInMs());
                // A commit hold still running (the commit panel's, a pull's): the suite waits it out by this.
                o.addProperty("holdMs", ConfigAutoCommitter.holdMs());
                o.addProperty("quietSeconds", GitPolicyRecord.get().quietSeconds());
                o.addProperty("protectedReason", DataDirGitManager.protectedReason());
                DataDirGitManager.Relation rel = DataDirGitManager.relation();
                o.addProperty("behind", rel.behind());
                o.addProperty("unrelated", rel.unrelated());
                if (rel.unrelated()) {
                    // Shown in the Join confirmation, so nobody deletes another gateway's files unawares.
                    DataDirGitManager.JoinDeletions gone = DataDirGitManager.joinDeletions();
                    JsonArray missing = new JsonArray();
                    gone.missing().stream().limit(20).forEach(missing::add);
                    o.add("joinDeletes", missing);
                    o.addProperty("joinDeletesCount", gone.missing().size());
                    JsonArray unversioned = new JsonArray();
                    gone.unversioned().stream().limit(20).forEach(unversioned::add);
                    o.add("joinUnversioned", unversioned);
                    o.addProperty("joinUnversionedCount", gone.unversioned().size());
                }
                o.addProperty("renameMaster", renameMaster);
                // What Remote sync pushes: the checked-out branch, and where it goes.
                String[] target = DataDirGitManager.pushTargetNow(remote);
                o.addProperty("pushFrom", target[0]);
                o.addProperty("pushTo", target[1]);
                long time = DataDirGitManager.getLastPushTime();
                if (time > 0) {
                    JsonObject lastPush = new JsonObject();
                    lastPush.addProperty("time", time);
                    String err = DataDirGitManager.getLastPushError();
                    lastPush.addProperty("ok", err == null);
                    if (err != null) {
                        lastPush.addProperty("error", err);
                    }
                    o.add("lastPush", lastPush);
                }
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleGetCredentials(RequestContext req, HttpServletResponse resp) {
        try {
            // Only the caller's own: credentials are per user, and another user's labels, hosts and
            // usernames are not theirs to see (nor to use: attaching one checks its owner).
            String actor = actor(req);
            JsonArray arr = new JsonArray();
            for (GitUserSshKeyRecord key : GitUserSshKeyRecord.listEverywhere()) {
                if (actor == null || !actor.equals(key.getIgnitionUser())) {
                    continue;
                }
                JsonObject c = new JsonObject();
                c.addProperty("id", key.getId());
                c.addProperty("type", "SSH");
                c.addProperty("label", key.getKeyName());
                c.addProperty("name", key.getKeyName());
                c.add("check", checkJson(CredentialCheck.get("SSH", key.getId())));
                addFrom(c, GitUserSshKeyRecord.TYPE, String.valueOf(key.getId()), key.definedIn());
                arr.add(c);
            }
            for (GitUserHttpsCredentialRecord cred : GitUserHttpsCredentialRecord.listEverywhere()) {
                if (actor == null || !actor.equals(cred.getIgnitionUser())) {
                    continue;
                }
                JsonObject c = new JsonObject();
                c.addProperty("id", cred.getId());
                c.addProperty("type", "HTTPS");
                c.addProperty("label", cred.getHostPattern() + " — " + cred.getUserName());
                c.addProperty("host", cred.getHostPattern());
                c.addProperty("username", cred.getUserName());
                c.add("check", checkJson(CredentialCheck.get("HTTPS", cred.getId())));
                addFrom(c, GitUserHttpsCredentialRecord.TYPE, String.valueOf(cred.getId()), cred.definedIn());
                arr.add(c);
            }
            JsonObject o = new JsonObject();
            o.add("credentials", arr);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** A credential's last check, or JSON null before the first one finishes. */
    static JsonElement checkJson(CredentialCheck.Result r) {
        if (r == null) {
            return com.inductiveautomation.ignition.common.gson.JsonNull.INSTANCE;
        }
        JsonObject o = new JsonObject();
        o.addProperty("checkedAt", r.checkedAt());
        o.addProperty("account", r.account());
        o.addProperty("expires", r.expires());
        o.addProperty("rejected", r.rejected());
        o.addProperty("error", r.error());
        if (r.scope() != null) {
            JsonObject scope = new JsonObject();
            scope.addProperty("kind", r.scope().kind());
            scope.addProperty("summary", r.scope().summary());
            JsonArray repos = new JsonArray();
            r.scope().repos().forEach(repos::add);
            scope.add("repos", repos);
            o.add("scope", scope);
        }
        JsonArray reach = new JsonArray();
        for (CredentialCheck.Reach x : r.reach()) {
            JsonObject t = new JsonObject();
            t.addProperty("target", x.target());
            t.addProperty("read", x.read());
            t.addProperty("push", x.push());
            t.addProperty("error", x.error());
            reach.add(t);
        }
        o.add("reach", reach);
        return o;
    }

    Object handleCheckCredential(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String type = optString(body, "type");
            if (!"SSH".equalsIgnoreCase(type) && !"HTTPS".equalsIgnoreCase(type)) {
                throw new RuntimeException("Unknown credential type: " + type);
            }
            if (CredentialCheck.check(type, optLong(body, "id")) == null) {
                throw new RuntimeException("No such credential.");
            }
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleSaveRemote(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String uri = optString(body, "uri");
            if (uri == null || uri.isBlank()) {
                throw new RuntimeException("A repository URI is required.");
            }
            PolicyGate.checkHost(uri.trim());
            String branch = optString(body, "branch");
            if (branch == null || branch.isBlank()) {
                branch = "main";
            }
            // Create/update the config remote's own credential in place from the inline secret
            // (no user-entered name; auto-derived), then link it. Keeps a single dedicated record.
            boolean ssh = !uri.trim().toLowerCase().startsWith("http");
            boolean reference = "reference".equalsIgnoreCase(optString(body, "mode"));
            GitConfigRemoteRecord existing = GitConfigRemoteRecord.get();
            // A stored secret was given for the old host; it is not sent to a new one unasked.
            boolean newHost = existing != null && existing.getUri() != null
                    && !hostOf(existing.getUri()).equalsIgnoreCase(hostOf(uri));
            String again = newHost ? " The host changed from " + hostOf(existing.getUri()) + " to " + hostOf(uri)
                    + ", so enter it again." : "";
            long sshKeyId = 0, httpsCredentialId = 0;
            if (ssh) {
                GitUserSshKeyRecord rec = existing != null && existing.getSshKeyId() > 0
                        ? GitUserSshKeyRecord.findById(existing.getSshKeyId()) : null;
                if (rec == null) {
                    rec = new GitUserSshKeyRecord();
                }
                rec.setIgnitionUser(actor(req));
                rec.setKeyName("Config repository (" + hostOf(uri) + ")");
                if (reference) {
                    SecretConfig kept = keptReference(body, rec.hasSecret() ? rec.getSecret() : null, newHost, again);
                    rec.setSSHKeySecret(kept);
                } else {
                    String key = optString(body, "key");
                    if (key != null && !key.isBlank()) {
                        rec.setSSHKey(key);
                    } else if (newHost || !rec.hasSecret()) {
                        throw new RuntimeException("A private key is required." + again);
                    }
                }
                rec.save();
                sshKeyId = rec.getId();
            } else {
                GitUserHttpsCredentialRecord rec = existing != null && existing.getHttpsCredentialId() > 0
                        ? GitUserHttpsCredentialRecord.findById(existing.getHttpsCredentialId()) : null;
                if (rec == null) {
                    rec = new GitUserHttpsCredentialRecord();
                }
                rec.setIgnitionUser(actor(req));
                rec.setHostPattern(hostOf(uri));
                String username = optString(body, "username");
                rec.setUserName(username == null ? "" : username.trim());
                if (reference) {
                    SecretConfig kept = keptReference(body, rec.hasSecret() ? rec.getSecret() : null, newHost, again);
                    rec.setPasswordSecret(kept);
                } else {
                    String password = optString(body, "password");
                    if (password != null && !password.isBlank()) {
                        rec.setPassword(password);
                    } else if (newHost || !rec.hasSecret()) {
                        throw new RuntimeException("A password/token is required." + again);
                    }
                }
                rec.save();
                httpsCredentialId = rec.getId();
            }
            DataDirGitManager.saveRemote(uri, branch, sshKeyId, httpsCredentialId);
            // The Credentials tab otherwise shows the last check of the old URL and secret (or the
            // other mode's) until the daily check.
            CredentialCheck.checkSoon(sshKeyId > 0 ? "SSH" : "HTTPS",
                    sshKeyId > 0 ? sshKeyId : httpsCredentialId);
            // Commit the new remote/credential resources synchronously so the History table
            // reflects them the moment the call returns, rather than after the async auto-commit's
            // quiesce window and the next poll. No-op if the tree is already clean; the later
            // auto-commit for the same change then finds nothing to do.
            DataDirGitManager.commitAllIfDirty("Configure config repository remote");
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * The Secret Provider and secret the config remote's credential points at, in the definition
     * {@code collection} names, for the drawer to prefill. WRITE: a READ user sees only that it
     * is a reference.
     */
    Object handleSecretRef(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String collection = ModeStore.target(optString(body, "collection"));
            return ModeStore.readingFrom(collection, () -> {
                JsonObject o = new JsonObject();
                GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
                SecretConfig secret = null;
                if (remote != null && remote.getSshKeyId() > 0) {
                    GitUserSshKeyRecord key = GitUserSshKeyRecord.findById(remote.getSshKeyId());
                    secret = key == null ? null : key.getSecret();
                } else if (remote != null && remote.getHttpsCredentialId() > 0) {
                    GitUserHttpsCredentialRecord cred = GitUserHttpsCredentialRecord.findById(remote.getHttpsCredentialId());
                    secret = cred == null ? null : cred.getSecret();
                }
                if (secret != null && secret.isReferenced()) {
                    o.addProperty("providerName", secret.getAsReferenced().getProviderName());
                    o.addProperty("secretName", secret.getAsReferenced().getSecretName());
                }
                return o.toString();
            });
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * The reference to save: the one named in the request, or with both names blank the stored
     * reference, so changing the branch or URL path needs nothing re-entered. A new host is asked
     * for again, as an embedded secret is.
     */
    static SecretConfig keptReference(JsonObject body, SecretConfig stored, boolean newHost, String again) {
        String p = optString(body, "providerName");
        String n = optString(body, "secretName");
        boolean blank = (p == null || p.isBlank()) && (n == null || n.isBlank());
        if (blank && !newHost && stored != null && stored.isReferenced()) {
            return stored;
        }
        if (blank && newHost) {
            throw new RuntimeException("A provider and secret name are required." + again);
        }
        return referencedSecret(body);
    }

    /** Builds a referenced {@link SecretConfig} from the request's providerName/secretName. */
    static SecretConfig referencedSecret(JsonObject body) {
        String providerName = optString(body, "providerName");
        String secretName = optString(body, "secretName");
        if (providerName == null || providerName.isBlank() || secretName == null || secretName.isBlank()) {
            throw new RuntimeException("A provider and secret name are required to reference a stored secret.");
        }
        return SecretConfig.referenced(providerName.trim(), secretName.trim());
    }

    /**
     * Whether a saved credential holds this Secret Provider reference and, for HTTPS, belongs to the
     * URL's host. An SSH key has no host: its secret never leaves the gateway, only a signature.
     */
    static boolean referenceInUse(SecretConfig cfg, String uri, boolean ssh) {
        String provider = cfg.getAsReferenced().getProviderName();
        String name = cfg.getAsReferenced().getSecretName();
        java.util.function.Predicate<SecretConfig> same = c -> c != null && c.isReferenced()
                && provider.equals(c.getAsReferenced().getProviderName())
                && name.equals(c.getAsReferenced().getSecretName());
        if (ssh) {
            return GitUserSshKeyRecord.listEverywhere().stream().anyMatch(k -> same.test(k.getSecret()));
        }
        return GitUserHttpsCredentialRecord.listEverywhere().stream().anyMatch(c -> same.test(c.getSecret())
                && PolicyGate.credentialMismatch(c.getHostPattern() == null ? "" : c.getHostPattern(), uri) == null);
    }

    /** Best-effort host extracted from a git URI, for auto-naming the credential. */
    static String hostOf(String uri) {
        if (uri == null) {
            return "remote";
        }
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("(?:://|@)([^/:]+)").matcher(uri.trim());
        return m.find() ? m.group(1) : "remote";
    }

    Object handleRemoveRemote(RequestContext req, HttpServletResponse resp) {
        try {
            // The delivery setting lives in the repository: with none (a remote kept after Delete
            // versioning) there is nothing to turn off, and the remote must still be removable.
            if (DataDirGitManager.isInitialized()) {
                ConfigSync.save(ConfigSync.MODE_OFF, "", ConfigSync.DEFAULT_INTERVAL_SECONDS);
            }
            DataDirGitManager.removeRemote();
            DataDirGitManager.commitAllIfDirty("Remove config repository remote");
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleTestRemote(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String uri = optString(body, "uri");
            PolicyGate.checkHost(uri);
            boolean ssh = uri != null && !uri.trim().toLowerCase().startsWith("http");
            boolean reference = "reference".equalsIgnoreCase(optString(body, "mode"));
            String username = optString(body, "username");
            String fingerprint = SshTransportConfigCallback.captureFingerprint(() -> {
                if (reference) {
                    // Resolve the referenced secret to plaintext for the test — only one a stored
                    // credential already uses for this host, never any provider secret at any URL.
                    SecretConfig cfg = referencedSecret(body);
                    if (!referenceInUse(cfg, uri, ssh)) {
                        throw new PolicyGate.Refused("Only a secret reference a saved credential already uses for"
                                + " this host can be tested. Save the remote first, or test with the secret typed in.",
                                "reference not in use");
                    }
                    Secret<?> secret = Secret.create(context, cfg);
                    Plaintext pt = secret.getPlaintext();
                    try {
                        String plain = pt.getAsString(java.nio.charset.StandardCharsets.UTF_8);
                        DataDirGitManager.testRemoteRaw(uri, ssh ? plain : null, username, ssh ? null : plain);
                    } finally {
                        pt.clear();
                    }
                } else {
                    String key = optString(body, "key");
                    String password = optString(body, "password");
                    String secretVal = ssh ? key : password;
                    if (secretVal == null || secretVal.isBlank()) {
                        // Editing without re-entering the embedded secret: test the saved credential.
                        GitConfigRemoteRecord remote = GitConfigRemoteRecord.get();
                        if (remote == null) {
                            throw new RuntimeException("Enter a secret to test, or save the remote first.");
                        }
                        DataDirGitManager.testRemote(uri, remote.getSshKeyId(), remote.getHttpsCredentialId());
                    } else {
                        DataDirGitManager.testRemoteRaw(uri, ssh ? key : null, username, ssh ? null : password);
                    }
                }
            });
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            if (ssh && fingerprint != null) {
                o.addProperty("fingerprint", fingerprint);
            }
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handlePush(RequestContext req, HttpServletResponse resp) {
        try {
            DataDirGitManager.Pushed pushed = DataDirGitManager.push();
            GitAudit.record(GitAudit.PUSH, webUser(req).orElse(null), null, pushed.to(),
                    DataDirGitManager.headAndBranch()[0],
                    "remote=" + pushed.uri() + "; from " + pushed.from()
                            + (pushed.tags().isEmpty() ? "" : " with tags " + String.join(", ", pushed.tags())));
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("from", pushed.from());
            o.addProperty("to", pushed.to());
            JsonArray tags = new JsonArray();
            pushed.tags().forEach(tags::add);
            o.add("tags", tags);
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleAddCredential(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String type = optString(body, "type");
            // mode ∈ inline (type the secret, encrypted at rest) | reference (point at a
            // Secret Provider secret). Defaults to inline so older callers keep working.
            String mode = optString(body, "mode");
            boolean reference = "reference".equalsIgnoreCase(mode);
            SecretConfig referenced = null;
            if (reference) {
                String providerName = optString(body, "providerName");
                String secretName = optString(body, "secretName");
                if (providerName == null || providerName.isBlank()
                        || secretName == null || secretName.isBlank()) {
                    throw new RuntimeException("A provider and secret name are required to reference a stored secret.");
                }
                referenced = SecretConfig.referenced(providerName.trim(), secretName.trim());
            }
            // With an id this edits that credential in place, so the projects using it stay linked
            // when its token is replaced. A blank inline secret keeps the stored one.
            long editId = optLong(body, "id");
            String actor = actor(req);
            JsonObject o = new JsonObject();
            if ("SSH".equalsIgnoreCase(type)) {
                String name = optString(body, "name");
                if (name == null || name.isBlank()) {
                    throw new RuntimeException("A key name is required.");
                }
                GitUserSshKeyRecord record = editId > 0
                        ? GitUserSshKeyRecord.findByIdAndUser(editId, actor) : new GitUserSshKeyRecord();
                if (record == null) {
                    throw new RuntimeException("No such SSH key for this user.");
                }
                record.setIgnitionUser(actor);
                record.setKeyName(name.trim());
                if (reference) {
                    record.setSSHKeySecret(referenced);
                } else {
                    String key = optString(body, "key");
                    if (key != null && !key.isBlank()) {
                        record.setSSHKey(key);
                    } else if (editId == 0) {
                        throw new RuntimeException("The private key is required.");
                    }
                }
                record.save();
                o.addProperty("id", record.getId());
                if (editId == 0) {
                    GitAudit.record(GitAudit.CREDENTIAL_ADDED, actor, null, null, null,
                            "SSH key '" + name.trim() + "'");
                }
            } else if ("HTTPS".equalsIgnoreCase(type)) {
                String host = optString(body, "host");
                String username = optString(body, "username");
                if (!PolicyGate.isHostPattern(host)) {
                    throw new IllegalArgumentException("Set the host this credential belongs to, such as"
                            + " github.com: it is only ever sent there.");
                }
                GitUserHttpsCredentialRecord record = editId > 0
                        ? GitUserHttpsCredentialRecord.findByIdAndUser(editId, actor)
                        : new GitUserHttpsCredentialRecord();
                if (record == null) {
                    throw new RuntimeException("No such credential for this user.");
                }
                record.setIgnitionUser(actor);
                record.setHostPattern(host.trim());
                record.setUserName(username == null ? "" : username.trim());
                if (reference) {
                    record.setPasswordSecret(referenced);
                } else {
                    String password = optString(body, "password");
                    if (password != null && !password.isBlank()) {
                        record.setPassword(password);
                    } else if (editId == 0) {
                        throw new RuntimeException("The password/token is required.");
                    }
                }
                record.save();
                o.addProperty("id", record.getId());
                if (editId == 0) {
                    GitAudit.record(GitAudit.CREDENTIAL_ADDED, actor, null, null, null,
                            "HTTPS credential " + record.getUserName() + "@" + record.getHostPattern());
                }
            } else {
                throw new RuntimeException("Unknown credential type: " + type);
            }
            CredentialCheck.checkSoon(type, o.get("id").getAsLong());
            o.addProperty("ok", true);
            o.addProperty("type", type.toUpperCase());
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    Object handleGetSecretProviders(RequestContext req, HttpServletResponse resp) {
        try {
            JsonArray providers = new JsonArray();
            for (ManagedSecretProvider provider : context.getSecretProviderManager().getProviders()) {
                JsonObject po = new JsonObject();
                po.addProperty("name", provider.getResource().name());
                JsonArray secrets = new JsonArray();
                try {
                    // ManagedSecretProvider extends SecretProvider, so list() is available directly.
                    for (String s : provider.list()) {
                        secrets.add(s);
                    }
                } catch (Exception e) {
                    // A provider that can't list (or doesn't support it) shouldn't blank the picker.
                    po.addProperty("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                po.add("secrets", secrets);
                providers.add(po);
            }
            JsonObject o = new JsonObject();
            o.add("providers", providers);
            return o.toString();
        } catch (Exception e) {
            // Degrade to inline-only rather than 500 the drawer.
            logger.warn("Could not list secret providers", e);
            JsonObject o = new JsonObject();
            o.add("providers", new JsonArray());
            return o.toString();
        }
    }

    Object handleDeinit(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            DataDirGitManager.deleteRepo(body != null && optBool(body, "removeRemote"));
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * A string field, or null when it is absent, null, or not a primitive.
     *
     * <p>The last case is deliberate: {@code getAsString()} on an object or array throws
     * {@code UnsupportedOperationException: JsonObject}, which surfaces as an opaque 500 naming
     * a Gson type rather than the field that was wrong. A front-end that sends the wrong shape
     * should get the field ignored and a validation message, not a stack trace.
     */
    static String optString(JsonObject body, String key) {
        if (body == null || !body.has(key)) {
            return null;
        }
        JsonElement value = body.get(key);
        return value.isJsonPrimitive() ? value.getAsString() : null;
    }

    static long optLong(JsonObject body, String key) {
        return body != null && body.has(key) && !body.get(key).isJsonNull()
                ? body.get(key).getAsLong() : 0L;
    }

    // ── Deployment modes and the Git policy (4.1.0) ────────────────────────────────────────────

    interface Handler {
        Object handle(RequestContext req, HttpServletResponse resp);
    }

    /**
     * A route whose operation can write projects: its answer says when what it wrote is not live yet
     * ({@code live: false} and a {@code note}, {@link ProjectLoad}).
     */
    static com.inductiveautomation.ignition.gateway.dataroutes.RouteHandler loads(
            com.inductiveautomation.ignition.gateway.dataroutes.RouteHandler h) {
        return (req, resp) -> {
            ProjectLoad.take();
            Object answer = h.handle(req, resp);
            return ProjectLoad.answer(answer, ProjectLoad.take());
        };
    }

    /**
     * A save route whose record writes go to {@code ?saveTo=} — core or the active mode. Left out,
     * each record is saved where it is defined now. From the query string, never the body: the
     * handlers read the body themselves.
     */
    com.inductiveautomation.ignition.gateway.dataroutes.RouteHandler scoped(Handler h) {
        return (req, resp) -> {
            String target;
            try {
                target = ModeStore.target(queryParam(req, "saveTo"));
            } catch (Exception e) {
                return error(resp, e);
            }
            // The record being edited is loaded from the same definition it is saved to, so a
            // blank secret keeps that mode's secret, not the effective one's.
            String t = target;
            return ModeStore.writingTo(t, () -> ModeStore.readingFrom(t, () -> h.handle(req, resp)));
        };
    }

    /**
     * {@code from} (the definition in use; for a record only another mode has, that mode) and
     * {@code defined} (every collection defining it).
     */
    static void addFrom(JsonObject o, com.inductiveautomation.ignition.common.resourcecollection.ResourceType type,
                                String name, String from) {
        JsonArray d = definedJson(type, name);
        o.addProperty("from", from != null ? from : d.isEmpty() ? null : d.get(0).getAsString());
        o.add("defined", d);
    }

    /** The collections defining one record, core first. */
    static JsonArray definedJson(com.inductiveautomation.ignition.common.resourcecollection.ResourceType type,
                                         String name) {
        JsonArray a = new JsonArray();
        ModeStore.definers(type, name).forEach(a::add);
        return a;
    }

    record RecordRef(com.inductiveautomation.ignition.common.resourcecollection.ResourceType type,
                             String name) {
    }

    /** The record a drawer edits, from {@code type} plus {@code project} or {@code id}/{@code credType}. */
    static RecordRef recordRef(JsonObject body) {
        String type = optString(body, "type");
        switch (type == null ? "" : type) {
            case "policy" -> {
                return new RecordRef(GitPolicyRecord.TYPE, null);
            }
            case "remote" -> {
                return new RecordRef(GitConfigRemoteRecord.TYPE, null);
            }
            case "runner" -> {
                return new RecordRef(GitRunnerRecord.TYPE, null);
            }
            case "sync" -> {
                GitSyncRecord r = GitSyncRecord.findByProject(optString(body, "project"));
                return r == null ? null : new RecordRef(GitSyncRecord.TYPE, String.valueOf(r.getId()));
            }
            case "credential" -> {
                return new RecordRef("SSH".equalsIgnoreCase(optString(body, "credType"))
                        ? GitUserSshKeyRecord.TYPE : GitUserHttpsCredentialRecord.TYPE,
                        String.valueOf(optLong(body, "id")));
            }
            default -> throw new IllegalArgumentException("Unknown record type '" + type + "'.");
        }
    }

    /**
     * One record's definition in one collection ({@code ?collection=}), in the shape the record's
     * own GET returns, plus {@code defined}. A collection with no definition answers core's, which
     * is what Create Override would copy.
     */
    Object handleGetDefinition(RequestContext req, HttpServletResponse resp) {
        try {
            String collection = ModeStore.target(queryParam(req, "collection"));
            JsonObject q = new JsonObject();
            for (String k : List.of("type", "project", "id", "credType")) {
                String v = queryParam(req, k);
                if (v != null) {
                    q.addProperty(k, v);
                }
            }
            String type = optString(q, "type");
            return ModeStore.readingFrom(collection, () -> {
                JsonObject o;
                switch (type == null ? "" : type) {
                    case "policy" -> o = policyJson();
                    case "remote" -> o = JsonParser.parseString(
                            String.valueOf(handleGetRemote(req, resp))).getAsJsonObject();
                    case "runner" -> o = JsonParser.parseString(
                            String.valueOf(handleGetRunner(req, resp))).getAsJsonObject();
                    case "sync" -> {
                        String project = optString(q, "project");
                        GitSyncRecord sync = GitSyncRecord.findByProject(project);
                        o = new JsonObject();
                        GitRunnerRecord runner = GitRunnerRecord.get();
                        o.addProperty("delivery", deliveryOf(runner, sync, project));
                        o.addProperty("keepProjectProperties", runner.keepsProjectProperties(project));
                        o.addProperty("syncBranch", sync == null ? "" : sync.getBranch());
                        o.addProperty("syncIntervalSeconds", sync == null
                                ? GitSyncRecord.DEFAULT_INTERVAL_SECONDS : sync.getIntervalSeconds());
                        o.addProperty("syncUser", sync == null ? "" : sync.getIgnitionUser());
                    }
                    case "credential" -> {
                        long id = optLong(q, "id");
                        boolean ssh = "SSH".equalsIgnoreCase(optString(q, "credType"));
                        o = new JsonObject();
                        if (ssh) {
                            GitUserSshKeyRecord k = GitUserSshKeyRecord.findById(id);
                            if (k != null) {
                                o.addProperty("name", k.getKeyName());
                                o.addProperty("secretMode", k.getSecret() != null
                                        && k.getSecret().isReferenced() ? "reference" : "inline");
                            }
                        } else {
                            GitUserHttpsCredentialRecord c = GitUserHttpsCredentialRecord.findById(id);
                            if (c != null) {
                                o.addProperty("host", c.getHostPattern());
                                o.addProperty("username", c.getUserName());
                                SecretConfig sc = c.getSecret();
                                boolean ref = sc != null && sc.isReferenced();
                                o.addProperty("secretMode", ref ? "reference" : "inline");
                            }
                        }
                    }
                    default -> throw new IllegalArgumentException("Unknown record type '" + type + "'.");
                }
                RecordRef ref = recordRef(q);
                o.addProperty("collection", collection == null ? ModeStore.CORE : collection);
                o.add("defined", ref == null ? new JsonArray() : definedJson(ref.type(), ref.name()));
                return o.toString();
            });
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /** Create Override: copy the record's definition in {@code from} (default core) into {@code mode}. */
    Object handleModeOverride(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String mode = ModeStore.target(optString(body, "mode"));
            String from = optString(body, "from");
            RecordRef ref = ModeStore.readingFrom(ModeStore.target(from), () -> recordRef(body));
            // A project with no delivery saved yet has nothing to copy; its first save in the
            // mode creates the record there.
            if (ref != null) {
                ModeStore.createOverride(ref.type(), ref.name(), from, mode);
                if ("remote".equals(optString(body, "type"))) {
                    DataDirGitManager.resyncOrigin();
                }
                DataDirGitManager.commitAllIfDirty("Override " + optString(body, "type") + " in " + mode);
                GitAudit.record(GitAudit.OVERRIDE_CREATED, actor(req), null, null, null,
                        recordLabel(body) + " in " + mode + " (copied from " + (from == null || from.isBlank()
                                ? ModeStore.CORE : from) + ")");
            }
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    static String queryParam(RequestContext req, String name) {
        String q = req.getRequest().getQueryString();
        if (q == null) {
            return null;
        }
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (k.equals(name)) {
                return java.net.URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /** The active mode, the policy's fields with where they come from, and what it refuses. */
    static JsonObject policyJson() {
        JsonObject o = new JsonObject();
        String mode = ModeStore.activeMode().orElse(null);
        o.addProperty("mode", mode);
        o.addProperty("from", GitPolicyRecord.definedIn());
        o.add("defined", definedJson(GitPolicyRecord.TYPE, null));
        GitPolicy p = GitPolicyRecord.get();
        o.addProperty("pushAllowed", p.push());
        o.addProperty("designerCommit", p.commit());
        o.addProperty("resetUndo", p.resetAndUndo());
        o.addProperty("branchSwitch", p.branches());
        o.addProperty("layoutSwitch", p.layout());
        o.addProperty("forcePushAllowed", p.forcePush());
        o.addProperty("allowInsecureRemotes", p.insecureRemotes());
        o.addProperty("githubMergedOnly", p.githubMerged());
        JsonArray gh = new JsonArray();
        p.gitHubHosts().forEach(gh::add);
        o.add("githubHosts", gh);
        o.addProperty("pullFastForwardOnly", p.fastForwardOnly());
        o.addProperty("commitQuietSeconds", p.quietSeconds());
        JsonArray deliveries = new JsonArray();
        p.deliveries().forEach(deliveries::add);
        o.add("deliveryModes", deliveries);
        JsonArray hosts = new JsonArray();
        p.hosts().forEach(hosts::add);
        o.add("allowedRemoteHosts", hosts);
        JsonObject refused = new JsonObject();
        for (PolicyGate.Action a : PolicyGate.Action.values()) {
            PolicyGate.Refused r = PolicyGate.decide(p, mode, a);
            if (r != null) {
                refused.addProperty(a.name(), r.getMessage());
            }
        }
        for (String d : GitPolicy.DELIVERY_MODES) {
            PolicyGate.Refused r = PolicyGate.decideDelivery(p, mode, d);
            if (r != null) {
                refused.addProperty("delivery:" + d, r.getMessage());
            }
        }
        o.add("refused", refused);
        return o;
    }

    static List<String> trimmed(List<String> in) {
        return in.stream().map(String::trim).filter(v -> !v.isEmpty()).toList();
    }

    static int quietSeconds(int s) {
        if (s < 1 || s > GitPolicy.MAX_QUIET_SECONDS) {
            throw new IllegalArgumentException("Auto-commit delay must be 1 to " + GitPolicy.MAX_QUIET_SECONDS
                    + " seconds.");
        }
        return s;
    }

    Object handleSavePolicy(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            // A field left out stays at its default (null), never "off".
            java.util.function.Function<String, Boolean> flag = k ->
                    body.has(k) && !body.get(k).isJsonNull() ? body.get(k).getAsBoolean() : null;
            List<String> deliveries = body.has("deliveryModes") ? trimmed(stringList(body, "deliveryModes")) : null;
            for (String d : deliveries == null ? List.<String>of() : deliveries) {
                if (!GitPolicy.DELIVERY_MODES.contains(d)) {
                    throw new IllegalArgumentException("Unknown delivery mode '" + d + "'.");
                }
            }
            GitPolicy saved = new GitPolicy(flag.apply("pushAllowed"),
                    flag.apply("designerCommit"), flag.apply("branchSwitch"),
                    flag.apply("layoutSwitch"), deliveries, trimmed(stringList(body, "allowedRemoteHosts")),
                    flag.apply("forcePushAllowed"), flag.apply("allowInsecureRemotes"),
                    flag.apply("githubMergedOnly"),
                    body.has("githubHosts") ? trimmed(stringList(body, "githubHosts")) : null,
                    flag.apply("pullFastForwardOnly"),
                    body.has("commitQuietSeconds") && !body.get("commitQuietSeconds").isJsonNull()
                            ? quietSeconds(body.get("commitQuietSeconds").getAsInt()) : null,
                    flag.apply("resetUndo"));
            GitPolicyRecord.save(saved);
            DataDirGitManager.commitAllIfDirty("Git policy changed");
            String in = queryParam(req, "saveTo");
            GitAudit.record(GitAudit.POLICY, actor(req), null, null,
                    DataDirGitManager.headAndBranch()[0],
                    "saved to " + (in == null || in.isBlank() ? "where it is defined" : in) + ": " + saved.summary());
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    /**
     * Deletes the active mode's override of one record so core's value applies:
     * {@code {"type":"policy"|"remote"|"runner"|"sync"|"credential", "id", "credType"}}.
     */
    Object handleModeReset(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String type = optString(body, "type");
            // Blank: the active mode's override, as 4.1.0's Reset to core did.
            String mode = ModeStore.target(optString(body, "mode"));
            RecordRef ref = ModeStore.readingFrom(mode, () -> recordRef(body));
            if (ref == null || !ModeStore.removeOverride(ref.type(), ref.name(), mode)) {
                throw new IllegalArgumentException("That record has no override in "
                        + (mode != null ? mode : "the active mode") + ".");
            }
            // The config remote resolves differently now; point origin at it before anything runs.
            if ("remote".equals(type)) {
                DataDirGitManager.resyncOrigin();
            }
            DataDirGitManager.commitAllIfDirty("Remove " + type + " override"
                    + (mode != null ? " in " + mode : ""));
            GitAudit.record(GitAudit.OVERRIDE_REMOVED, actor(req), null, null, null,
                    recordLabel(body) + (mode != null ? " in " + mode : ""));
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }


    /** What an override route names, for an audit row: "policy", "credential 3", "sync Example_A". */
    /**
     * The audit row for a Create Override, Move Definition or Remove Override done with the
     * platform's own Resource Definitions menu, which calls the platform's resource routes and so
     * passes none of this module's. Written only when the record's definitions show the action
     * happened, so the page cannot write a row for something that did not.
     */
    Object handleOverrideAudit(RequestContext req, HttpServletResponse resp) {
        try {
            JsonObject body = new Gson().fromJson(req.readBody(), JsonObject.class);
            String action = String.valueOf(optString(body, "action"));
            String from = ModeStore.target(optString(body, "from"));
            String to = ModeStore.target(optString(body, "to"));
            RecordRef ref = recordRef(body);
            List<String> d = ref == null ? List.of() : ModeStore.definers(ref.type(), ref.name());
            boolean happened = switch (action) {
                case "create" -> to != null && d.contains(to);
                case "move" -> to != null && from != null && d.contains(to) && !d.contains(from);
                case "remove" -> from != null && !d.contains(from);
                default -> false;
            };
            if (!happened) {
                throw new IllegalArgumentException("The record's definitions do not show that " + action + ".");
            }
            String detail = switch (action) {
                case "create" -> recordLabel(body) + " in " + to + " (copied from "
                        + (from == null ? ModeStore.CORE : from) + ")";
                case "move" -> recordLabel(body) + " moved from " + from + " to " + to;
                default -> recordLabel(body) + " in " + from;
            };
            GitAudit.record("remove".equals(action) ? GitAudit.OVERRIDE_REMOVED : GitAudit.OVERRIDE_CREATED,
                    actor(req), null, null, null, detail);
            return ok();
        } catch (Exception e) {
            return error(resp, e);
        }
    }

    static String recordLabel(JsonObject body) {
        String type = optString(body, "type");
        String key = optString(body, "project");
        if (key == null || key.isBlank()) {
            key = body.has("id") && !body.get("id").isJsonNull() ? body.get("id").getAsString() : "";
        }
        return (type == null ? "record" : type) + (key.isBlank() ? "" : " " + key);
    }

    static String ok() {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        return o.toString();
    }

    /** Runner access, on the Credentials tab: whether it is on, and whether a token exists. */
    Object handleGetRunner(RequestContext req, HttpServletResponse resp) {
        try {
            GitRunnerRecord cfg = GitRunnerRecord.get();
            JsonObject o = new JsonObject();
            o.addProperty("enabled", cfg.isEnabled());
            // Never the token itself: it is shown once, when generated.
            o.addProperty("hasToken", cfg.hasToken());
            o.addProperty("from", cfg.definedIn());
            o.add("defined", definedJson(GitRunnerRecord.TYPE, null));
            return o.toString();
        } catch (Exception e) {
            return error(resp, e);
        }
    }
}
