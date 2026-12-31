package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.common.BasicDataset;
import com.inductiveautomation.ignition.common.Dataset;
import com.inductiveautomation.ignition.common.rpc.RpcInterface;
import com.inductiveautomation.ignition.common.rpc.RpcSerializer;
import com.inductiveautomation.ignition.common.rpc.proto.ObjectSerializers;
import com.inductiveautomation.ignition.common.rpc.proto.ProtoRpcSerializer;

import java.util.List;

@RpcInterface(packageId = "com.operametrix.ignition.git")
public interface GitScriptInterface {

    /**
     * Shared RPC serializer for the 8.3 RPC mechanism. The same instance is referenced by the
     * gateway ({@code GatewayRpcImplementation.of}) and the Designer
     * ({@code GatewayConnection.getRpcInterface}) so both sides agree on the wire format.
     *
     * <p>{@code ProtoRpcSerializer} has no built-in support for Ignition {@link Dataset}, so the
     * several {@code Dataset}-returning methods below would silently round-trip as empty without
     * an explicit adapter. {@code BasicDataset}/{@code Dataset} are {@link java.io.Serializable}
     * (this is how the pre-8.3 RPC moved them), so a Java-serialization binary adapter is
     * registered for both the concrete and interface types.
     */
    RpcSerializer SERIALIZER = ProtoRpcSerializer.newBuilder()
            .addBinaryAdapter(BasicDataset.class, ObjectSerializers.forUnsafeObject(BasicDataset.class))
            .addBinaryAdapter(Dataset.class, ObjectSerializers.forUnsafeObject(Dataset.class))
            .build();

    boolean pull(String projectName, String userName, String remoteName, boolean importTags, boolean importTheme,
                 boolean importImages) throws Exception;
    boolean push(String projectName, String userName, String remoteName, boolean pushAllBranches, boolean pushTags, boolean forcePush) throws Exception;
    boolean commit(String projectName, String userName, List<String> changes, String message, boolean amend);
    Dataset getUncommitedChanges(String projectName, String userName);
    boolean isRegisteredUser(String projectName, String userName);

    /** Snapshot the gateway's tag-provider state into the project directory as JSON files. */
    boolean snapshotTags(String projectName);

    /** Snapshot the gateway's Perspective theme files into the project directory. */
    boolean snapshotThemes(String projectName);

    /** Snapshot the gateway's image manager state into the project directory. */
    boolean snapshotImages(String projectName);

    void setupLocalRepo(String projectName, String userName) throws Exception;

    List<String> getRemoteBranches(String projectName) throws Exception;
    String getCurrentBranch(String projectName) throws Exception;
    boolean createBranch(String projectName, String branchName) throws Exception;
    /**
     * Switch branch. Returns "" when done; otherwise the note to show the user: the switch was made,
     * but the uncommitted changes saved for the branch were kept in the stash, unapplied.
     */
    String checkoutBranch(String projectName, String branchName) throws Exception;

    /**
     * Per local branch: name, upstream (null if none), gone, ahead, merged, protectedReason (null,
     * "current", or what else needs the branch). Columns: String, String, Boolean, Integer,
     * Boolean, String.
     */
    Dataset getLocalBranchInfo(String projectName) throws Exception;

    /**
     * Delete a local branch. Returns {@link BranchDeleteResult#encode} text: empty when deleted,
     * otherwise why it was refused. Without {@code force}, unmerged and unpushed branches refuse;
     * protected branches refuse either way.
     */
    String deleteBranch(String projectName, String branchName, boolean force) throws Exception;

    /** Safe-delete each name. Dataset columns: branch, ok, reason. */
    Dataset cleanupBranches(String projectName, List<String> branchNames) throws Exception;

    /**
     * The gateway's repository layout: "separate" (each project its own repository) or "combined"
     * (one gateway repository; branches, remotes and delivery are gateway-wide).
     */
    String getRepositoryLayout();

    /**
     * What the gateway's Git policy refuses here, one "ACTION\tshort reason" line each (PUSH,
     * FORCE_PUSH, DESIGNER_COMMIT, BRANCH_SWITCH, LAYOUT_SWITCH). Empty when everything is allowed.
     */
    List<String> getPolicyRefusals();

    /**
     * What this Designer session's last operation left to say about loading the project: the gateway is
     * still reading its projects, could not, or cannot read the project.json that came in. Given once;
     * empty when everything is live.
     */
    String takeLoadNote(String projectName);

    /** Check whether the given project is registered in the gateway's git configuration. */
    boolean isProjectRegistered(String projectName);

    /**
     * Register a project with git and initialize the local repository in one atomic operation.
     * Creates the project config record, user credentials record, and calls setupLocalRepo.
     * On failure, rolls back any created records.
     */
    boolean initializeProject(String projectName, String repoUri, String ignitionUser,
                              long sshKeyId, long httpsCredentialId) throws Exception;

    /** Get old (HEAD) and new (working tree) content for a resource, for diff viewing.
     *  Returns a 2-element list: [oldContent, newContent]. */
    List<String> getResourceDiff(String projectName, String resourcePath);

    /** Get paginated commit history for the project repository.
     *  Returns a Dataset with columns: hash, shortHash, author, date, message. */
    Dataset getCommitHistory(String projectName, int skip, int limit);

    /** Get the list of files changed in a specific commit.
     *  Returns a list of strings in format "CHANGE_TYPE:path". */
    List<String> getCommitFiles(String projectName, String commitHash);

    /** Get the old and new content for a file at a specific commit.
     *  Returns a 2-element list: [oldContent, newContent]. */
    List<String> getCommitFileDiff(String projectName, String commitHash, String filePath);

    /**
     * Discard uncommitted changes to the given resource paths, as the Versioning page's Discard
     * does: kept first in a backup ref ({@code refs/gitcfg/backup/<time>-discard}, 7 days) and
     * recorded for Undo. Refused when the policy's Reset and undo is off. Returns
     * [the outcome message, the id {@link #undoDiscard} takes ("" when Undo is not available)].
     */
    List<String> discardChanges(String projectName, List<String> paths) throws Exception;

    /**
     * Undo the discard {@link #discardChanges} returned {@code undoId} for, putting its files back
     * from the backup; refused once anything else was done in the repository since. Returns the
     * outcome message.
     */
    String undoDiscard(String projectName, String undoId) throws Exception;

    /**
     * The project's folder backups, newest first: the paths below the gateway's data folder
     * ({@code var/git-release/kept/<project>/<UTC time>}) where a copy of the project folder was kept
     * before a release, a link to a remote with commits or a Pull with no commit yet replaced its
     * files. Each stays 7 days.
     */
    List<String> projectBackups(String projectName) throws Exception;

    /**
     * Initialize a local-only git repository (no remote) for the given project.
     * Creates DB records with an empty URI, does git init + initial commit.
     */
    boolean initializeLocalProject(String projectName, String ignitionUser) throws Exception;

    /** Create a new commit that reverses the changes of the specified commit (git revert). */
    boolean revertCommit(String projectName, String userName, String commitHash) throws Exception;

    /** Check whether the given project has a remote repository configured. */
    boolean hasRemoteRepository(String projectName);

    /** Fetch from a remote without merging. Updates remote-tracking branches only. */
    boolean fetch(String projectName, String userName, String remoteName) throws Exception;

    /** List all remotes configured in the project's git repository. Returns Dataset with [name, url]. */
    Dataset listRemotes(String projectName) throws Exception;

    /** Add a named remote with URL. Use setRemoteCredentialRef to attach credentials afterwards. */
    boolean addRemote(String projectName, String remoteName, String remoteUrl,
                      String ignitionUser) throws Exception;

    /** Remove a named remote and its credentials. */
    boolean removeRemote(String projectName, String remoteName, String ignitionUser) throws Exception;

    /** Update a remote's URL. Credentials remain unchanged; use setRemoteCredentialRef to change them. */
    boolean setRemoteUrl(String projectName, String remoteName, String newUrl,
                         String ignitionUser) throws Exception;

    /** Get list of files currently in merge conflict. */
    List<String> getConflictingFiles(String projectName);

    /** Resolve a single conflicting file. stage is "OURS" or "THEIRS". */
    boolean resolveConflict(String projectName, String filePath, String stage);

    /** Abort the current merge (hard reset to HEAD). */
    boolean abortMerge(String projectName);

    /** Complete the merge commit after all conflicts are resolved. */
    boolean completeMergeCommit(String projectName, String userName) throws Exception;

    /** Get ours (HEAD) and theirs (MERGE_HEAD) content for a conflicting file.
     *  Returns a 2-element list: [oursContent, theirsContent]. */
    List<String> getConflictDiff(String projectName, String filePath);

    // ── User-level credential management ──────────────────────────────

    /** Save a user-level SSH key. */
    boolean saveUserSshKey(String ignitionUser, String keyName, String sshKey);

    /** Delete a user-level SSH key by ID. Clears any FK references in remote credential records. */
    boolean deleteUserSshKey(String ignitionUser, long keyId);

    /** List all SSH keys for a user. Returns Dataset with columns: id, keyName. */
    Dataset listUserSshKeys(String ignitionUser);

    /** Save or update a user-level HTTPS credential for a specific host. */
    boolean saveUserHttpsCredential(String ignitionUser, String hostPattern,
                                     String userName, String password);

    /** Delete a user-level HTTPS credential by ID. Clears any FK references in remote credential records. */
    boolean deleteUserHttpsCredential(String ignitionUser, long credentialId);

    /** List all HTTPS credentials for a user. Returns Dataset with columns: id, hostPattern, userName. */
    Dataset listUserHttpsCredentials(String ignitionUser);

    /** Associate a remote with a user-level credential (SSH key or HTTPS). Pass 0 for unused ID. */
    boolean setRemoteCredentialRef(String projectName, String remoteName, String ignitionUser,
                                    long sshKeyId, long httpsCredentialId);

    /** Get the credential FK currently associated with a remote for a user.
     *  Returns a one-row Dataset with columns: sshKeyId, httpsCredentialId (both 0 if none). */
    Dataset getRemoteCredentialRef(String projectName, String remoteName, String ignitionUser);

}
