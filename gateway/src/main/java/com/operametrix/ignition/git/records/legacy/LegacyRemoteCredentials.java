package com.operametrix.ignition.git.records.legacy;

import com.inductiveautomation.ignition.gateway.localdb.persistence.IdentityField;
import com.inductiveautomation.ignition.gateway.localdb.persistence.LongField;
import com.inductiveautomation.ignition.gateway.localdb.persistence.PersistentRecord;
import com.inductiveautomation.ignition.gateway.localdb.persistence.RecordMeta;
import com.inductiveautomation.ignition.gateway.localdb.persistence.StringField;

/**
 * Read-only legacy view of the pre-8.3 {@code GitRemoteCredentialsRecord} SimpleORM table,
 * used solely by {@link GitLegacyImporter}.
 */
public class LegacyRemoteCredentials extends PersistentRecord {
    static final RecordMeta<LegacyRemoteCredentials> META =
            new RecordMeta<>(LegacyRemoteCredentials.class, "GitRemoteCredentialsRecord");
    static final IdentityField ID = new IdentityField(META);
    static final LongField PROJECT_ID = new LongField(META, "ProjectId");
    static final StringField IGNITION_USER = new StringField(META, "IgnitionUser");
    static final StringField REMOTE_NAME = new StringField(META, "RemoteName");
    static final LongField SSH_KEY_ID = new LongField(META, "SshKeyId");
    static final LongField HTTPS_CREDENTIAL_ID = new LongField(META, "HttpsCredentialId");

    @Override
    public RecordMeta<?> getMeta() {
        return META;
    }
}
