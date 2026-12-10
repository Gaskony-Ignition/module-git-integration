package com.operametrix.ignition.git;

import org.junit.jupiter.api.Test;

import java.util.List;

import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;

/** The local branch rows built from the gateway's dataset, and the text each shows. */
class BranchPopupRowsTest {

    private static final String[] COLS = {"name", "upstream", "gone", "ahead", "merged", "protectedReason"};

    @Test
    void rowsReadEachColumnAndTreatOnlyTrueAsTrue() {
        List<BranchPopup.Row> rows = BranchPopup.rows(ds(COLS,
                new Object[] {"main", "origin/main", false, 0, false, "current"},
                new Object[] {"feature", null, true, 3L, true, null},
                new Object[] {"odd", "origin/odd", null, 0, "true", null}));
        assertThat(rows).containsExactly(
                new BranchPopup.Row("main", "origin/main", false, 0, false, "current"),
                new BranchPopup.Row("feature", null, true, 3, true, null),
                new BranchPopup.Row("odd", "origin/odd", false, 0, false, null));
    }

    @Test
    void labelNamesWhatIsWorthKnowingBeforeADelete() {
        BranchPopup.Row r = new BranchPopup.Row("feature", null, true, 2, true, "protected by policy");
        assertThat(r.label(false)).isEqualTo("feature  [gone]  [merged]  ↑2  (protected by policy)");
        // The current branch is merged into itself; saying so is noise.
        assertThat(r.label(true)).isEqualTo("feature  [gone]  ↑2  (protected by policy)");
        assertThat(new BranchPopup.Row("main", "origin/main", false, 0, false, "current").label(true)).isEqualTo("main");
        assertThat(new BranchPopup.Row("x", null, false, 0, false, null).toString()).isEqualTo("x");
    }
}
