# Troubleshooting

## "Not live yet": a Pull or a release worked, but the gateway runs the version before (4.12.1)

The files are in place, and the module found that the gateway runs something else. The message says which of
these it is:

- **Still reading its projects.** Ignition reads every project in one scan, so one slow or hung
  folder (network storage, usually) holds up all of them. The change goes live when the scan ends. If it
  never does, look for the folder that does not answer.
- **Could not read its projects.** The scan failed; the gateway log says why.
- **Ignition loads no project while the project.json of another one cannot be read.** One such file, in any
  project, holds up all of them. Put the one that is named right; the next Pull, release or repo update loads the rest.
- **Ignition loads no project while one has a folder whose name it cannot read**, such as `Load %`. Ignition stores that
  resource as `Load %25`. **Rename the folder as the message says before the gateway is restarted: Ignition does not
  start with it.** A release of the named project, or a Pull that has the right name, puts it right too.
- **project.json cannot be read.** The file was on disk already: the module brings none in (next section).
  Ignition keeps the whole project as it was. **Put the file right before the gateway is restarted: Ignition
  does not start with a project.json it cannot read.** Pull the good version, or correct the file in
  `data/projects/<project>/`.

## Refused: a project.json cannot be read (4.12.1)

**Symptom.** A Pull, a switch, a release or another action says "Nothing was changed: ...'s project.json in ...
cannot be read".

**Cause.** What would come in has a project.json that stops Ignition from starting: not valid JSON (a comma too
many, text after the end, conflict markers), an empty file, a list or a plain value instead of an object, a null
or an object where a text or a yes/no belongs, or a folder of that name. A missing project.json does not stop it.

**Fix.** Commit a corrected `project.json` in the remote and try again. In Combined one project's file refuses the
whole Pull, as the gateway has one repository. A commit that has the bad file stays as it is: for a switch, a
reset, a revert or a cherry-pick choose another one. A branch here that ends with one: correct it in the remote,
delete the branch here and switch to the remote's.

**"has a name Ignition cannot read" (4.12.1).** Refused in the same way: a folder with a `%` that is not
an encoding, such as `Load %`. It comes from a project export that was unzipped and committed. Rename it in the
remote to the name in the message (`Load %25`) and commit. In a release zip the gateway does this itself. A script
whose name is only dots or slashes is refused too, as the gateway hangs at its next start: give it another name.

**In conflict.** When both sides changed the same lines of a project.json, the file on disk stays this gateway's until
you resolve it, so the merged text starts from it, without conflict markers.

**The gateway already does not start.** Its log and `/StatusPing` say `FAULTED` with a JSON error. Correct or
move away the `project.json` in `data/projects/<project>/`, then start it.

## Resources from the repository are missing in the Designer (4.12.1)

**Symptom.** Logs warns that Ignition does not show what is inside a folder.

**Cause.** The folder holds a `resource.json` of its own. Ignition then takes the folder for a resource
and drops everything below it. Ignition writes no such file for a folder; it comes from a repository
made by hand or by another tool.

**Fix.** Delete that `resource.json` where it is only a folder, or move what is inside elsewhere, and commit.

## Nothing can be committed: a lock file is in the way (4.12.1)

**Symptom.** A commit, or the auto-commit, fails and names `.git/index.lock`.

**Cause.** Git makes that file while it writes a commit. Either another git is writing the repository
at that moment, perhaps on another machine or in another container that has the folder too, or one was stopped
in the middle and the file stayed. Logs names one that is there when the gateway starts, with its age.

**Fix.** If it is still there a minute later and no git is running on that folder anywhere, delete it. The
gateway never deletes it: it cannot see a git that runs elsewhere.

## A remote over HTTPS fails with a certificate error (4.3.0)

**Symptom.** Push, Pull or Test connection fails with `PKIX path building failed` or
`unable to find valid certification path`, against a server that worked before
4.3.0.

**Cause.** Versions before 4.3.0 turned TLS certificate checks off in every
repository they created (`http.sslVerify=false`); 4.3.0 turns them back on at
start-up. A server whose certificate comes from a private or self-signed CA is
no longer trusted blindly.

**Fix.** Add the CA certificate to the truststore of the gateway's Java runtime
and restart the gateway, e.g.

```text
keytool -importcert -alias corp-git-ca -file corp-ca.crt \
  -keystore <ignition>/lib/runtime/jre-nix/lib/security/cacerts -storepass changeit
```

(Linux path, default store password; Windows has `jre-win`. A container needs it in the image or
a mounted truststore). Turning certificate checks off again is not an option.


## The Designer vanishes on macOS, with no error

**Symptom.** The Designer window disappears outright — no dialog, no stack
trace, nothing in `designerlauncher.log`, and nothing on the gateway. It often
follows a git pull, which is why it gets reported against this module.

**Cause.** A JDK bug, not this module.
[JDK-8341311](https://bugs.openjdk.org/browse/JDK-8341311) changed how VoiceOver
counts items in a `JPopupMenu` and introduced a regression, filed as
[JDK-8372757](https://bugs.openjdk.org/browse/JDK-8372757):
`CAccessibility.getCurrentAccessiblePopupMenu` holds the popup's Java component
through a weak reference, and the native `[MenuAccessibility
accessibilityChildren]` does not check whether that reference has gone. If the
component is garbage-collected while macOS's accessibility layer still holds the
native peer, the JVM aborts.

There is no Java exception because the JVM never gets that far — it dies in
`libawt_lwawt` on the AppKit main thread. The evidence lives only in
`~/Library/Logs/DiagnosticReports/java-*.ips`, as `EXC_BAD_ACCESS` /
`SIGABRT` with `[MenuAccessibility accessibilityChildren]` on the faulting
stack.

**Affected runtimes.** The regression shipped in **17.0.17** and the fix lands
in **17.0.21**, so 17.0.17 through 17.0.20 are exposed. The Designer's JVM comes
from the gateway, not the Mac — check
`~/.ignition/cache/resources/runtimes/`.

**It needs an accessibility client to be active.** VoiceOver, Voice Control,
Zoom or Full Keyboard Access. Without one, nothing queries the menu and the bug
cannot fire. Zoom and Full Keyboard Access are the two people leave on without
thinking of them as assistive tech.

**Why a pull looks like the trigger.** The documented reproduction is: open a
popup, force a garbage collection, open one again. A pull allocates heavily —
JGit, diffs, resource deserialisation — so it reliably supplies the GC between
two popups. Any `JComboBox` in the Designer is backed by a `JPopupMenu`, so the
Designer's own dropdowns trigger this exactly as readily as this module's
right-click menus do.

**Fixes, in order of how quickly they work:**

1. Turn off the accessibility feature — System Settings → Accessibility. The
   crash cannot occur without one.
2. Move the gateway to an Ignition build carrying JDK 17.0.21 or later. This
   cannot be patched on the Mac alone, because the launcher downloads its
   runtime from the gateway.
