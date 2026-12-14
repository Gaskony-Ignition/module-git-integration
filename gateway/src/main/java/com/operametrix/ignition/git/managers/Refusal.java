package com.operametrix.ignition.git.managers;

/**
 * A remote action the gateway will not do as things stand (no remote, no credential, a tag already on
 * the remote elsewhere, a pull that is not a fast-forward). Worded for the page; routes answer 409.
 */
public final class Refusal extends RuntimeException {
    private final java.util.List<String> conflicts;

    public Refusal(String message) {
        this(message, java.util.List.of());
    }

    /** A pull refused because its merge conflicts: the files, so the page can offer to resolve them. */
    public Refusal(String message, java.util.List<String> conflicts) {
        super(message);
        this.conflicts = java.util.List.copyOf(conflicts);
    }

    public java.util.List<String> conflicts() {
        return conflicts;
    }
}
