package com.operametrix.ignition.git.managers;

import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The first checkout of a project's remote branch over a repository with no commit yet: a project
 * linked to a remote that already has commits, or a Pull on a repository whose first checkout
 * never happened. The checkout is forced and followed by {@code clean -d} and a hard reset, so the
 * project's files become the remote's. They are kept first, every file as it is on disk, in a root
 * commit under {@code refs/gitcfg/backup/<UTC time>-link} (seven days, as every backup): there is
 * no HEAD to keep them on top of, and a never-versioned project has no other copy.
 */
public final class ProjectLink {

    private static final Logger logger = LoggerFactory.getLogger(ProjectLink.class);

    /** The kind in the backup ref's name. */
    public static final String KIND = "link";

    private ProjectLink() {
    }

    /**
     * Keeps the project's files in a {@code -link} backup, then checks out {@code branch} from
     * {@code remoteName}'s tracking ref over them, under the tree lock. Returns the backup ref, null
     * when the folder held no file. Callers hold the writers' lock.
     */
    public static String checkoutOver(Git git, String remoteName, String branch) throws Exception {
        return GitManager.inTree(git, () -> {
            Repository r = git.getRepository();
            String backup = backup(r);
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
            return backup;
        });
    }

    /** Every file of the work tree but {@code .git}, gitignored ones too, in a {@code -link} backup. */
    static String backup(Repository r) throws IOException {
        Path work = r.getWorkTree().toPath();
        List<String> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(work)) {
            for (Path p : walk.sorted().toList()) {
                Path rel = work.relativize(p);
                if (rel.getNameCount() == 0 || rel.getName(0).toString().equals(".git")
                        || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                files.add(rel.toString().replace('\\', '/'));
            }
        }
        if (files.isEmpty()) {
            return null;
        }
        String ref = PageReset.writeBackup(r, r.resolve("HEAD"), files, KIND, null);
        PageReset.prune(r, System.currentTimeMillis());
        logger.info("Before the first checkout of the remote over {}, its {} file(s) were kept in {}.",
                work, files.size(), ref);
        return ref;
    }

    /** The {@code -link} backups in the repository at {@code root}, newest first; none without one. */
    public static List<String> backups(Path root) throws IOException {
        if (!Files.isDirectory(root.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Git git = Git.open(root.toFile())) {
            List<String> out = new ArrayList<>();
            for (Ref ref : git.getRepository().getRefDatabase().getRefsByPrefix(PageReset.BACKUP_PREFIX)) {
                String name = ref.getName();
                if (name.matches(".*-" + KIND + "(-\\d+)?$")) {
                    out.add(name);
                }
            }
            out.sort(Comparator.reverseOrder());
            return out;
        }
    }
}
