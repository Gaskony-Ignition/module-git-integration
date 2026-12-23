package com.operametrix.ignition.git;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;

/**
 * Keeps the gateway's reason on a failed RPC. The 8.3 client proxy throws the gateway's error as a
 * checked exception; on a method of {@link GitScriptInterface} that declares no {@code throws}
 * (discardChanges, abortMerge, resolveConflict, commit...) Java wraps it in an
 * {@link UndeclaredThrowableException} whose own message is null, so the Designer showed
 * "Failed to discard changes: null" for a policy refusal. This rethrows the gateway's message.
 */
final class RpcReasons {

    private RpcReasons() {
    }

    static GitScriptInterface wrap(GitScriptInterface target) {
        return (GitScriptInterface) Proxy.newProxyInstance(GitScriptInterface.class.getClassLoader(),
                new Class<?>[]{GitScriptInterface.class}, (proxy, method, args) -> {
                    try {
                        return method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw unwrap(e.getCause());
                    }
                });
    }

    static Throwable unwrap(Throwable t) {
        if (t instanceof UndeclaredThrowableException u && u.getCause() != null) {
            Throwable gw = u.getCause();
            return new RuntimeException(gw.getMessage() == null ? gw.toString() : gw.getMessage(), gw);
        }
        return t;
    }
}
