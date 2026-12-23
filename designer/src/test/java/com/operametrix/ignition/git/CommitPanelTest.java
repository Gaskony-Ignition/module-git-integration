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

    @Test
    void pullPushAndFetchAreLabelledButtonsThatEachRunTheirAction() {
        List<String> ran = new ArrayList<>();
        panel.setOnPullRequested(() -> ran.add("pull"));
        panel.setOnPushRequested(() -> ran.add("push"));
        panel.setOnFetchRequested(() -> ran.add("fetch"));
        for (String name : List.of("Pull", "Push", "Fetch")) {
            AbstractButton b = Edt.call(() -> Swing.button(panel, name));
            assertThat(Edt.call(b::getText)).as("labelled, not an icon alone").isEqualTo(name);
            assertThat(Edt.call(b::isEnabled)).isTrue();
            click(b);
        }
        assertThat(ran).containsExactly("pull", "push", "fetch");
    }

    @Test
    void thePolicyDisablesPushWithTheReasonAndLeavesPullAndFetch() {
        refuse("PUSH\toff in deployment mode Prod");
        AbstractButton push = Edt.call(() -> Swing.button(panel, "Push"));
        assertThat(Edt.call(push::isEnabled)).isFalse();
        assertThat(Edt.call(push::getText)).isEqualTo("Push (off in deployment mode Prod)");
        assertThat(Edt.call(() -> Swing.button(panel, "Pull").isEnabled())).isTrue();
        assertThat(Edt.call(() -> Swing.button(panel, "Fetch").isEnabled())).isTrue();
        refuse();
        assertThat(Edt.call(push::isEnabled)).isTrue();
        assertThat(Edt.call(push::getText)).isEqualTo("Push");
    }

    @Test
    void aPanelBuiltAfterThePolicyIsKnownStartsWithPushDisabled() {
        refuse("PUSH\toff in deployment mode Prod");
        CommitPanel later = Edt.call(CommitPanel::new);
        assertThat(Edt.call(() -> Swing.button(later, "Push").isEnabled())).isFalse();
    }

    @Test
    void discardSaysWhatIsKeptAndForHowLongThenSendsTheResource() {
        List<List<String>> sent = new ArrayList<>();
        panel.setOnDiscardRequested(sent::add);
        fx.confirm.set(javax.swing.JOptionPane.YES_OPTION);
        Edt.run(() -> panel.discardItem("views/A").doClick());
        assertThat(sent).containsExactly(List.of("views/A"));
        assertThat(fx.dialogsSaying("The gateway keeps them in a backup for 7 days")).hasSize(1);
        assertThat(fx.dialogsSaying("Undo, offered next, puts them back")).hasSize(1);
        assertThat(fx.dialogsSaying("cannot be undone")).isEmpty();
    }

    @Test
    void aDeclinedDiscardSendsNothing() {
        List<List<String>> sent = new ArrayList<>();
        panel.setOnDiscardRequested(sent::add);
        fx.confirm.set(javax.swing.JOptionPane.NO_OPTION);
        Edt.run(() -> panel.discardItem("views/A").doClick());
        assertThat(sent).isEmpty();
    }

    @Test
    void thePolicysResetAndUndoDisablesDiscardWithTheReason() {
        refuse("RESET_UNDO\toff in deployment mode Prod");
        javax.swing.JMenuItem item = Edt.call(() -> panel.discardItem("views/A"));
        assertThat(item.getText()).isEqualTo("Discard Changes (off in deployment mode Prod)");
        assertThat(item.isEnabled()).isFalse();
        refuse();
        assertThat(Edt.call(() -> panel.discardItem("views/A").isEnabled())).isTrue();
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
