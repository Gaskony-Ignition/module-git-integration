package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.Constants;

import java.nio.file.Path;

/**
 * The first checkout of a project's remote branch over a repository with no commit yet: a project
 * linked to a remote that already has commits, or a Pull on a repository whose first checkout
 * never happened. The checkout is forced and followed by {@code clean -d} and a hard reset, so the
 * project's files become the remote's. A copy of the project folder is kept first, every time
 * ({@link ProjectBackup}).
 */
public final class ProjectLink {

    private ProjectLink() {
    }

    /**
     * Copies the project folder to a backup, then checks out {@code branch} from
     * {@code remoteName}'s tracking ref over it, under the tree lock. Returns the backup's path.
     * A failure after the copy names it. Callers hold the writers' lock.
     */
    public static Path checkoutOver(Git git, String project, String remoteName, String branch) throws Exception {
        return GitManager.inTree(git, () -> {
            var tip = git.getRepository().resolve(Constants.R_REMOTES + remoteName + "/" + branch);
            if (tip != null) {
                ProjectFile.check(git.getRepository(), tip);
            }
            Path backup = ProjectBackup.copyAside(project, git.getRepository().getWorkTree().toPath());
            try {
                git.checkout()
                        .setName(branch)
                        .setCreateBranch(true)
                        .setForced(true)
                        .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
                        .setStartPoint(remoteName + "/" + branch)
                        .call();
                // Without cleanDirectories this is `git clean -f`, which leaves a whole untracked
                // folder alone: a view the remote deleted survived a clone and showed as Added on the
                // pulling gateway.
                git.clean().setForce(true).setCleanDirectories(true).call();
                git.reset().setMode(ResetCommand.ResetType.HARD).call();
            } catch (Exception e) {
                // With DETAILS the page and the Designer show this sentence, not only the cause's.
                throw new RuntimeException(PullGuard.plain(e) + "; the project folder as it was is kept for 7 days at "
                        + ProjectBackup.shown(backup) + PullGuard.DETAILS + e, e);
            }
            return backup;
        });
    }
}
