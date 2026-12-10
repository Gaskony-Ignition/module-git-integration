package com.operametrix.ignition.git;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.AbstractButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.JTextArea;
import java.util.ArrayList;
import java.util.List;

import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

/** The Commit panel built for real: what Commit does while a commit runs and after it ends. */
class CommitPanelTest {

    private DesignerFixture fx;
    private CommitPanel panel;
    private final List<String> commits = new ArrayList<>();

    @BeforeEach
    void setUp() {
        fx = new DesignerFixture();
        panel = Edt.call(CommitPanel::new);
        panel.setOnCommitRequested((changes, message, amend) -> commits.add(changes + "|" + message + "|" + amend));
        panel.setChangesData(ds(new String[] {"resource", "type"}, new Object[] {"views/A", "Modified"},
                new Object[] {"views/B", "Created"}));
        Edt.flush();
    }

    @AfterEach
    void tearDown() {
        refuse();
        fx.close();
    }

    private void refuse(String... lines) {
        doReturn(List.of(lines)).when(fx.rpc).getPolicyRefusals();
        PolicyRefusals.refresh();
        Edt.flush();
    }

    private AbstractButton commit() {
        return Edt.call(() -> Swing.button(panel, "Commit"));
    }

    private void type(String message, boolean tickFirst) {
        Edt.run(() -> {
            Swing.one(panel, JTextArea.class).setText(message);
            Swing.one(panel, JTable.class).setValueAt(tickFirst, 0, 0);
        });
    }

    private void click(AbstractButton b) {
        Edt.run(b::doClick);
    }

    @Test
    void commitIsDisabledWhileOneRunsSoASecondClickStartsNothing() {
        type("first", true);
        click(commit());
        assertThat(commits).containsExactly("[views/A]|first|false");
        assertThat(Edt.call(() -> commit().isEnabled())).isFalse();
        click(commit());
        assertThat(commits).hasSize(1);
    }

    @Test
    void aFailedCommitKeepsTheMessageAndAmendAndEnablesCommitAgain() {
        type("keep me", true);
        Edt.run(() -> Swing.one(panel, JCheckBox.class).doClick());
        click(commit());
        panel.commitFinished(false);
        Edt.flush();
        assertThat(Edt.call(() -> Swing.one(panel, JTextArea.class).getText())).isEqualTo("keep me");
        assertThat(Edt.call(() -> Swing.one(panel, JCheckBox.class).isSelected())).isTrue();
        assertThat(Edt.call(() -> commit().isEnabled())).isTrue();
    }

    @Test
    void aSuccessfulCommitClearsTheMessageAndAmend() {
        type("done", true);
        Edt.run(() -> Swing.one(panel, JCheckBox.class).doClick());
        click(commit());
        assertThat(commits).containsExactly("[views/A]|done|true");
        panel.commitFinished(true);
        Edt.flush();
        assertThat(Edt.call(() -> Swing.one(panel, JTextArea.class).getText())).isEmpty();
        assertThat(Edt.call(() -> Swing.one(panel, JCheckBox.class).isSelected())).isFalse();
        assertThat(Edt.call(() -> commit().isEnabled())).isTrue();
        // Amend was cleared too: with no file ticked, a commit is refused again.
        type("next", false);
        click(commit());
        assertThat(commits).hasSize(1);
    }

    @Test
    void anEmptyMessageOrNoTickedFileIsRefusedWithoutStartingACommit() {
        type("   ", true);
        click(commit());
        type("msg", false);
        click(commit());
        assertThat(commits).isEmpty();
        assertThat(fx.dialogsSaying("Please enter a commit message.")).hasSize(1);
        assertThat(fx.dialogsSaying("Please select at least one file to commit.")).hasSize(1);
        assertThat(Edt.call(() -> commit().isEnabled())).isTrue();
    }

    @Test
    void amendNeedsNoTickedFile() {
        type("reword", false);
        Edt.run(() -> Swing.one(panel, JCheckBox.class).doClick());
        click(commit());
        assertThat(commits).containsExactly("[]|reword|true");
    }

    @Test
    void thePolicyDisablesCommitWithTheReasonAndARunningCommitOutlastsItsLifting() {
        refuse("DESIGNER_COMMIT\toff in deployment mode Prod");
        assertThat(Edt.call(() -> commit().getText())).isEqualTo("Commit (off in deployment mode Prod)");
        assertThat(Edt.call(() -> commit().isEnabled())).isFalse();

        refuse();
        assertThat(Edt.call(() -> commit().getText())).isEqualTo("Commit");
        type("msg", true);
        click(commit());
        refuse("PUSH\toff");
        refuse();
        assertThat(Edt.call(() -> commit().isEnabled())).as("still committing").isFalse();
    }

    @Test
    void aPanelBuiltAfterThePolicyIsKnownStartsDisabled() {
        refuse("DESIGNER_COMMIT\toff in deployment mode Prod");
        CommitPanel later = Edt.call(CommitPanel::new);
        assertThat(Edt.call(() -> Swing.button(later, "Commit").isEnabled())).isFalse();
        assertThat(Edt.call(() -> Swing.button(later, "Commit").getText())).isEqualTo("Commit (off in deployment mode Prod)");
    }

    @Test
    void aRefreshKeepsTheTickedFiles() {
        type("msg", true);
        panel.setChangesData(ds(new String[] {"resource", "type"}, new Object[] {"views/C", "Deleted"},
                new Object[] {"views/A", "Modified"}));
        Edt.flush();
        click(commit());
        assertThat(commits).containsExactly("[views/A]|msg|false");
        assertThat(Edt.call(() -> changesLabel().getText())).isEqualTo("Changes (2)");
    }

    @Test
    void theGatewaysRefusalIsShownEscaped() {
        panel.showError("<b>leftover .git</b> & more");
        Edt.flush();
        assertThat(Edt.call(() -> changesLabel().getText()))
                .isEqualTo("<html>Changes unavailable: &lt;b>leftover .git&lt;/b> &amp; more</html>");
        assertThat(Edt.call(() -> Swing.one(panel, JTable.class).getRowCount())).isZero();
    }

    private JLabel changesLabel() {
        for (JLabel l : Swing.all(panel, JLabel.class)) {
            if (l.getText() != null && l.getText().contains("Changes")) {
                return l;
            }
        }
        throw new AssertionError("no Changes label");
    }
}
