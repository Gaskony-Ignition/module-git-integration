package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.designer.navtree.NavTreePanel;
import com.inductiveautomation.ignition.designer.navtree.model.AbstractResourceNavTreeNode;
import com.inductiveautomation.ignition.designer.navtree.model.BadgeTreeCellRenderer;
import com.jidesoft.docking.DockingManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JTree;
import javax.swing.border.Border;
import javax.swing.border.CompoundBorder;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;

import static com.operametrix.ignition.git.DesignerFixture.ds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * The change badges on the Project Browser: which rows get a dot and its colour, including the
 * roll-up onto folders. The dot is read back by painting the row's border.
 */
class GitChangeBadgesTest {

    private static final Color MODIFIED = new Color(0xE2, 0xA0, 0x3F);
    private static final Color CREATED = new Color(0x58, 0xA6, 0x4B);
    private static final Color DELETED = new Color(0xD1, 0x3B, 0x3B);

    private DesignerFixture fx;
    private JTree tree;

    @BeforeEach
    void setUp() {
        fx = new DesignerFixture();
        BadgeTreeCellRenderer designers = mock(BadgeTreeCellRenderer.class);
        doReturn(new JLabel("row")).when(designers)
                .getTreeCellRendererComponent(any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyBoolean());
        tree = Edt.call(JTree::new);
        Edt.run(() -> tree.setCellRenderer(designers));
        NavTreePanel browser = mock(NavTreePanel.class);
        doReturn(tree).when(browser).getTree();
        DockingManager docking = mock(DockingManager.class);
        doReturn(browser).when(docking).getFrame("Project Browser");
        doReturn(docking).when(fx.context).getDockingManager();
        GitChangeBadges.install(fx.context);
        Edt.flush();
    }

    @AfterEach
    void tearDown() {
        GitChangeBadges.uninstall();
        fx.close();
    }

    private static String p(String path) {
        return DesignerFixture.path(path).toString();
    }

    /** The colour of the dot drawn on {@code path}'s row, or null when it has none. */
    private Color dot(String path) {
        AbstractResourceNavTreeNode node = mock(AbstractResourceNavTreeNode.class);
        doReturn(DesignerFixture.path(path)).when(node).getResourcePath();
        return Edt.call(() -> {
            JComponent row = (JComponent) tree.getCellRenderer()
                    .getTreeCellRendererComponent(tree, node, false, false, true, 0, false);
            Border b = row.getBorder();
            if (!(b instanceof CompoundBorder)) {
                return null;
            }
            BufferedImage img = new BufferedImage(40, 24, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            ((CompoundBorder) b).getInsideBorder().paintBorder(row, g, 0, 0, 40, 24);
            g.dispose();
            // The dot's centre: 9 px across, one in from the left and the bottom.
            return new Color(img.getRGB(5, 24 - 6), true);
        });
    }

    @Test
    void eachChangedResourceGetsItsKindsColour() {
        GitChangeBadges.update(ds(new String[] {"resource", "type"},
                new Object[] {p("views/A"), "Modified"},
                new Object[] {p("views/B"), "Created"},
                new Object[] {p("views/C"), null}));
        Edt.flush();
        assertThat(dot("views/A")).isEqualTo(MODIFIED);
        assertThat(dot("views/B")).isEqualTo(CREATED);
        assertThat(dot("views/C")).as("uncommitted").isEqualTo(MODIFIED);
        assertThat(dot("views/Untouched")).isNull();
    }

    @Test
    void aDeletionRollsUpRedAndOutranksAPlainChangeButNotTheFoldersOwn() {
        GitChangeBadges.update(ds(new String[] {"resource", "type"},
                new Object[] {p("views/Pumps/P1"), "Modified"},
                new Object[] {p("views/Pumps/P2"), "Deleted"},
                new Object[] {p("views/Tanks/T1"), "Modified"},
                new Object[] {p("views/Own"), "Created"},
                new Object[] {p("views/Own/Child"), "Deleted"}));
        Edt.flush();
        assertThat(dot("views/Pumps")).isEqualTo(DELETED);
        assertThat(dot("views/Tanks")).isEqualTo(MODIFIED);
        assertThat(dot("views/Own")).isEqualTo(CREATED);
    }

    @Test
    void aRefreshWithNoChangesClearsTheDots() {
        GitChangeBadges.update(ds(new String[] {"resource", "type"}, new Object[] {p("views/A"), "Modified"}));
        GitChangeBadges.update(ds(new String[] {"resource", "type"}));
        Edt.flush();
        assertThat(dot("views/A")).isNull();
    }

    @Test
    void aRowRenderedAgainAndAgainGetsOneDotNotNestedOnes() {
        GitChangeBadges.update(ds(new String[] {"resource", "type"}, new Object[] {p("views/A"), "Modified"}));
        GitChangeBadges.install(fx.context);
        Edt.flush();
        AbstractResourceNavTreeNode node = mock(AbstractResourceNavTreeNode.class);
        doReturn(DesignerFixture.path("views/A")).when(node).getResourcePath();
        // The Designer reuses one row component for every row it paints.
        Border b = Edt.call(() -> {
            JComponent row = null;
            for (int i = 0; i < 3; i++) {
                row = (JComponent) tree.getCellRenderer()
                        .getTreeCellRendererComponent(tree, node, false, false, true, 0, false);
            }
            return row.getBorder();
        });
        assertThat(b).isInstanceOf(CompoundBorder.class);
        assertThat(((CompoundBorder) b).getOutsideBorder() instanceof CompoundBorder).isFalse();
    }
}
