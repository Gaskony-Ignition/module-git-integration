package com.operametrix.ignition.git.managers;

/**
 * A remote action the gateway will not do as things stand (no remote, no credential, a tag already on
 * the remote elsewhere, a pull that is not a fast-forward). Worded for the page; routes answer 409.
 */
public final class Refusal extends RuntimeException {
    public Refusal(String message) {
        super(message);
    }
}
