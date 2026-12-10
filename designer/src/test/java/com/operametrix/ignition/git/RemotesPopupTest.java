package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.common.Dataset;
import org.junit.jupiter.api.Test;

import javax.swing.JComboBox;
import java.util.ArrayList;
import java.util.List;

import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;

/** The Remotes form's credential list and what is attached on Save. */
class RemotesPopupTest {

    private static final Dataset SSH = ds(new String[] {"id", "keyName"},
            new Object[] {1L, "deploy"}, new Object[] {2L, "personal"});
    private static final Dataset HTTPS = ds(new String[] {"id", "hostPattern", "userName"},
            new Object[] {1L, "github.com", "alice"}, new Object[] {2L, "gitlab.com", "alice"},
            new Object[] {3L, "example.com", "bob"});

    private final JComboBox<String> dropdown = new JComboBox<>();
    private final List<Long> ids = new ArrayList<>();

    private long selected() {
        return ids.get(dropdown.getSelectedIndex());
    }

    @Test
    void editingTheUrlKeepsThePickedCredential() {
        Boolean listed = RemotesPopup.fillCredentials(dropdown, ids, null, true, SSH, HTTPS);
        dropdown.setSelectedIndex(2);
        // Each keystroke in the URL rebuilds the list.
        listed = RemotesPopup.fillCredentials(dropdown, ids, listed, true, SSH, HTTPS);
        listed = RemotesPopup.fillCredentials(dropdown, ids, listed, true, SSH, HTTPS);
        assertThat(selected()).isEqualTo(3L);
        assertThat(dropdown.getSelectedItem()).isEqualTo("example.com (bob)");
        assertThat(listed).isTrue();
    }

    @Test
    void switchingKindDoesNotCarryAnIdAcross() {
        // The two kinds number their ids separately, so the same id names different credentials.
        Boolean listed = RemotesPopup.fillCredentials(dropdown, ids, null, true, SSH, HTTPS);
        dropdown.setSelectedIndex(1);
        listed = RemotesPopup.fillCredentials(dropdown, ids, listed, false, SSH, HTTPS);
        assertThat(ids).containsExactly(1L, 2L);
        assertThat(dropdown.getSelectedItem()).isEqualTo("deploy");
        assertThat(listed).isFalse();
    }

    @Test
    void aFreshFormDoesNotKeepTheLastFormsPick() {
        RemotesPopup.fillCredentials(dropdown, ids, null, false, SSH, HTTPS);
        dropdown.setSelectedIndex(1);
        // Opening the form resets the kind listed to null.
        RemotesPopup.fillCredentials(dropdown, ids, null, false, SSH, HTTPS);
        assertThat(dropdown.getSelectedItem()).isEqualTo("deploy");
    }

    @Test
    void aCredentialThatWentAwayFallsBackToTheFirst() {
        Boolean listed = RemotesPopup.fillCredentials(dropdown, ids, null, true, SSH, HTTPS);
        dropdown.setSelectedIndex(2);
        Dataset fewer = ds(new String[] {"id", "hostPattern", "userName"}, new Object[] {1L, "github.com", "alice"});
        RemotesPopup.fillCredentials(dropdown, ids, listed, true, SSH, fewer);
        assertThat(dropdown.getSelectedItem()).isEqualTo("github.com (alice)");
    }

    @Test
    void noSavedCredentialsShowsAPlaceholderWithNoId() {
        RemotesPopup.fillCredentials(dropdown, ids, null, false, null, HTTPS);
        assertThat(ids).isEmpty();
        assertThat(dropdown.getItemCount()).isEqualTo(1);
        assertThat(dropdown.getItemAt(0)).isEqualTo("(no credentials configured)");
    }

    @Test
    void aCredentialIsAttachedOnlyToARemoteTheGatewayAccepted() {
        assertThat(RemotesPopup.credentialToAttach(false, true, 3L)).isNull();
        assertThat(RemotesPopup.credentialToAttach(false, false, 2L)).isNull();
        assertThat(RemotesPopup.credentialToAttach(true, true, 3L)).containsExactly(0L, 3L);
        assertThat(RemotesPopup.credentialToAttach(true, false, 2L)).containsExactly(2L, 0L);
        assertThat(RemotesPopup.credentialToAttach(true, true, 0L)).isNull();
    }
}
