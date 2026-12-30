package com.operametrix.ignition.git;

import static com.operametrix.ignition.git.GatewayScriptModule.caller;
import static com.operametrix.ignition.git.GatewayScriptModule.requireOwnCredentials;
import com.operametrix.ignition.git.automation.GitAudit;
import com.operametrix.ignition.git.managers.GitManager;
import com.operametrix.ignition.git.managers.PolicyGate;
import com.operametrix.ignition.git.managers.PracticeProject;
import com.operametrix.ignition.git.records.GitProjectsConfigRecord;
import com.operametrix.ignition.git.records.GitRemoteCredentialsRecord;
import com.operametrix.ignition.git.records.GitUserHttpsCredentialRecord;
import com.operametrix.ignition.git.records.GitUserSshKeyRecord;
import com.inductiveautomation.ignition.common.BasicDataset;
import com.inductiveautomation.ignition.common.Dataset;
import com.inductiveautomation.ignition.common.util.DatasetBuilder;
import com.inductiveautomation.ignition.common.util.LoggerEx;
import java.util.List;
import static com.operametrix.ignition.git.managers.GitManager.getGitProjectConfigRecord;
import static com.operametrix.ignition.git.managers.GitManager.getRemoteCredentialsRecord;

/** The Designer's calls for a user's own SSH keys, HTTPS credentials and a remote's credential. */
public abstract class UserCredentialScripts extends AbstractScriptModule {

    /** The session's open project: see the implementation. */
    abstract String project(String projectName);

    abstract String remoteUrlQuietly(String projectName, String remoteName);

    // ── User-level SSH key management ─────────────────────────────────

    @Override
    protected boolean saveUserSshKeyImpl(String ignitionUser, String keyName, String sshKey) {
        ignitionUser = caller(ignitionUser);
        try {
            // Update an existing key with the same name in place, otherwise create a new one.
            GitUserSshKeyRecord record = GitUserSshKeyRecord.findByUserAndKeyName(ignitionUser, keyName);
            boolean added = record == null;
            if (added) {
                record = new GitUserSshKeyRecord();
                record.setIgnitionUser(ignitionUser);
                record.setKeyName(keyName);
            }
            record.setSSHKey(sshKey);
            record.save();
            if (added) {
                GitAudit.record(GitAudit.CREDENTIAL_ADDED, ignitionUser, null, null, null,
                        "SSH key '" + keyName + "'; from the Designer");
            }
            return true;
        } catch (Exception e) {
            logger.error("Error saving user SSH key", e);
            return false;
        }
    }

    @Override
    protected boolean deleteUserSshKeyImpl(String ignitionUser, long keyId) {
        ignitionUser = caller(ignitionUser);
        try {
            GitUserSshKeyRecord record = GitUserSshKeyRecord.findByIdAndUser(keyId, ignitionUser);
            if (record == null) {
                return false;
            }

            // Clear FK references in remote credential records pointing to this key
            List<GitRemoteCredentialsRecord> refs = GitRemoteCredentialsRecord.listBySshKeyId(keyId);
            for (GitRemoteCredentialsRecord ref : refs) {
                ref.setSshKeyId(0);
                ref.save();
            }

            record.delete();
            GitAudit.record(GitAudit.CREDENTIAL_REMOVED, ignitionUser, null, null, null,
                    "SSH key '" + record.getKeyName() + "'; from the Designer");
            return true;
        } catch (Exception e) {
            logger.error("Error deleting user SSH key", e);
            return false;
        }
    }

    @Override
    protected Dataset listUserSshKeysImpl(String ignitionUser) {
        ignitionUser = caller(ignitionUser);
        try {
            List<GitUserSshKeyRecord> keys = GitUserSshKeyRecord.listByUser(ignitionUser);
            DatasetBuilder builder = new DatasetBuilder();
            builder.colNames("id", "keyName");
            builder.colTypes(Long.class, String.class);
            for (GitUserSshKeyRecord key : keys) {
                builder.addRow(key.getId(), key.getKeyName());
            }
            return builder.build();
        } catch (Exception e) {
            logger.error("Error listing user SSH keys", e);
            return new BasicDataset();
        }
    }

    // ── User-level HTTPS credential management ────────────────────────

    @Override
    protected boolean saveUserHttpsCredentialImpl(String ignitionUser, String hostPattern,
                                                   String userName, String password) {
        ignitionUser = caller(ignitionUser);
        if (!PolicyGate.isHostPattern(hostPattern)) {
            throw new IllegalArgumentException("Set the host this credential belongs to, such as github.com:"
                    + " it is only ever sent there.");
        }
        try {
            // Check if a credential already exists for this user+host
            GitUserHttpsCredentialRecord existing =
                    GitUserHttpsCredentialRecord.findByUserAndHostPattern(ignitionUser, hostPattern);
            if (existing != null) {
                existing.setUserName(userName);
                if (password != null && !password.isEmpty()) {
                    existing.setPassword(password);
                }
                existing.save();
            } else {
                GitUserHttpsCredentialRecord record = new GitUserHttpsCredentialRecord();
                record.setIgnitionUser(ignitionUser);
                record.setHostPattern(hostPattern);
                record.setUserName(userName);
                record.setPassword(password);
                record.save();
                GitAudit.record(GitAudit.CREDENTIAL_ADDED, ignitionUser, null, null, null,
                        "HTTPS credential " + userName + "@" + hostPattern + "; from the Designer");
            }
            return true;
        } catch (Exception e) {
            logger.error("Error saving user HTTPS credential", e);
            return false;
        }
    }

    @Override
    protected boolean deleteUserHttpsCredentialImpl(String ignitionUser, long credentialId) {
        ignitionUser = caller(ignitionUser);
        try {
            GitUserHttpsCredentialRecord record =
                    GitUserHttpsCredentialRecord.findByIdAndUser(credentialId, ignitionUser);
            if (record == null) {
                return false;
            }

            // Clear FK references in remote credential records pointing to this credential
            List<GitRemoteCredentialsRecord> refs =
                    GitRemoteCredentialsRecord.listByHttpsCredentialId(credentialId);
            for (GitRemoteCredentialsRecord ref : refs) {
                ref.setHttpsCredentialId(0);
                ref.save();
            }

            record.delete();
            GitAudit.record(GitAudit.CREDENTIAL_REMOVED, ignitionUser, null, null, null,
                    "HTTPS credential " + record.getUserName() + "@" + record.getHostPattern() + "; from the Designer");
            return true;
        } catch (Exception e) {
            logger.error("Error deleting user HTTPS credential", e);
            return false;
        }
    }

    @Override
    protected Dataset listUserHttpsCredentialsImpl(String ignitionUser) {
        ignitionUser = caller(ignitionUser);
        try {
            List<GitUserHttpsCredentialRecord> creds =
                    GitUserHttpsCredentialRecord.listByUser(ignitionUser);
            DatasetBuilder builder = new DatasetBuilder();
            builder.colNames("id", "hostPattern", "userName");
            builder.colTypes(Long.class, String.class, String.class);
            for (GitUserHttpsCredentialRecord cred : creds) {
                builder.addRow(cred.getId(), cred.getHostPattern(), cred.getUserName());
            }
            return builder.build();
        } catch (Exception e) {
            logger.error("Error listing user HTTPS credentials", e);
            return new BasicDataset();
        }
    }

    // ── Remote credential association ─────────────────────────────────

    @Override
    protected boolean setRemoteCredentialRefImpl(String projectName, String remoteName,
                                                  String ignitionUser, long sshKeyId,
                                                  long httpsCredentialId) {
        projectName = project(projectName);
        ignitionUser = caller(ignitionUser);
        // Only the practice origin goes without; another remote the learner adds takes a credential.
        if (PracticeProject.is(projectName) && PracticeProject.ownsRemote(GitManager.getDataFolderPath(), projectName,
                List.of(remoteUrlQuietly(projectName, remoteName)))) {
            throw new IllegalStateException(projectName + "'s origin is a folder on this gateway; it needs no"
                    + " credential.");
        }
        if (GitManager.combinedFor(projectName)) {
            throw new IllegalStateException("Project '" + projectName + "' has no credential of its own in"
                    + " the Combined layout: every project uses the gateway repository's remote and"
                    + " credential, set in Configure versioning.");
        }
        requireOwnCredentials(ignitionUser, sshKeyId, httpsCredentialId);
        try {
            GitRemoteCredentialsRecord creds = getRemoteCredentialsRecord(
                    projectName, ignitionUser, remoteName);
            if (creds == null) {
                // Create a minimal record to hold the FK reference
                GitProjectsConfigRecord projectRecord = getGitProjectConfigRecord(projectName);
                creds = new GitRemoteCredentialsRecord();
                creds.setProjectId(projectRecord.getId());
                creds.setIgnitionUser(ignitionUser);
                creds.setRemoteName(remoteName);
            }
            creds.setSshKeyId(sshKeyId);
            creds.setHttpsCredentialId(httpsCredentialId);
            creds.save();
            return true;
        } catch (Exception e) {
            logger.error("Error setting remote credential reference", e);
            return false;
        }
    }

    @Override
    protected Dataset getRemoteCredentialRefImpl(String projectName, String remoteName,
                                                 String ignitionUser) {
        projectName = project(projectName);
        ignitionUser = caller(ignitionUser);
        DatasetBuilder builder = new DatasetBuilder();
        builder.colNames(List.of("sshKeyId", "httpsCredentialId"));
        builder.colTypes(List.of(Long.class, Long.class));
        try {
            if (GitManager.combinedFor(projectName)) {
                com.operametrix.ignition.git.records.GitConfigRemoteRecord gw =
                        com.operametrix.ignition.git.records.GitConfigRemoteRecord.get();
                builder.addRow(gw == null ? 0L : gw.getSshKeyId(), gw == null ? 0L : gw.getHttpsCredentialId());
                return builder.build();
            }
            GitRemoteCredentialsRecord creds = getRemoteCredentialsRecord(
                    projectName, ignitionUser, remoteName);
            long sshKeyId = creds != null ? creds.getSshKeyId() : 0L;
            long httpsCredentialId = creds != null ? creds.getHttpsCredentialId() : 0L;
            builder.addRow(sshKeyId, httpsCredentialId);
        } catch (Exception e) {
            logger.error("Error getting remote credential reference", e);
            builder.addRow(0L, 0L);
        }
        Dataset ds = builder.build();
        return ds != null ? ds : new BasicDataset();
    }

    final LoggerEx logger = LoggerEx.newBuilder().build(getClass());

}
