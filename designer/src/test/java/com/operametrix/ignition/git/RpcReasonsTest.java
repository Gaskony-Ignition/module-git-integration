package com.operametrix.ignition.git;

import org.junit.jupiter.api.Test;

import java.lang.reflect.UndeclaredThrowableException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** A refusal on an RPC method with no throws clause reaches the Designer with the gateway's reason. */
class RpcReasonsTest {

    @Test
    void anUndeclaredGatewayErrorKeepsItsMessage() {
        GitScriptInterface real = mock(GitScriptInterface.class);
        // What the 8.3 client proxy throws for a gateway error on discardChanges (no throws clause).
        doThrow(new UndeclaredThrowableException(new Exception("Reset, discard and undo are off on this gateway (Git policy).")))
                .when(real).discardChanges(anyString(), any());

        assertThatThrownBy(() -> RpcReasons.wrap(real).discardChanges("P", List.of("a")))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Reset, discard and undo are off on this gateway (Git policy).");
    }

    @Test
    void anyOtherErrorPassesThroughUnchanged() {
        GitScriptInterface real = mock(GitScriptInterface.class);
        IllegalStateException e = new IllegalStateException("as thrown");
        doThrow(e).when(real).abortMerge(anyString());

        assertThatThrownBy(() -> RpcReasons.wrap(real).abortMerge("P")).isSameAs(e);
    }
}
