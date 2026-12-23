package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.client.util.gui.ErrorUtil;
import com.inductiveautomation.ignition.common.BasicDataset;
import com.inductiveautomation.ignition.common.Dataset;
import com.inductiveautomation.ignition.common.ImmutableBytes;
import com.inductiveautomation.ignition.common.resourcecollection.ChangeOperation;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceId;
import com.inductiveautomation.ignition.common.resourcecollection.ResourcePath;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceSignature;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceType;
import com.inductiveautomation.ignition.designer.model.DesignerContext;
import com.inductiveautomation.ignition.designer.project.DesignableProject;
import com.inductiveautomation.ignition.designer.tabbedworkspace.ResourceEditor;
import com.inductiveautomation.ignition.designer.tabbedworkspace.TabbedResourceWorkspace;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.invocation.InvocationOnMock;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.Frame;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.withSettings;

/**
 * A Designer with no gateway: a mocked {@link GitScriptInterface} that records which calls ran on
 * the EDT, a mocked DesignerContext with one project and one open editor tab, and the dialogs
 * (JOptionPane, ErrorUtil, the progress dialog) stood in for on the EDT, where they are shown.
 * The tests run headless, and a modal dialog would also block the EDT.
 */
public final class DesignerFixture implements AutoCloseable {

    public static final String PROJECT = "Proj";
    public static final String USER = "alice";

    /** What a dialog said: the JOptionPane or ErrorUtil method and its message. */
    public record Shown(String method, String message) {
    }

    public final GitScriptInterface rpc;
    /** Every RPC made, by method name, in order. */
    public final List<String> rpcCalls = new CopyOnWriteArrayList<>();
    /** RPCs made on the EDT: must stay empty. */
    public final List<String> rpcOnEdt = new CopyOnWriteArrayList<>();

    public final DesignerContext context;
    public final FakeFrame frame;
    public final DesignableProject project;
    /** The project's unsaved Designer edits. */
    public final List<ChangeOperation> changes = new CopyOnWriteArrayList<>();
    public final TabbedResourceWorkspace tabs;
    public final ResourcePath openTab = path("views/Open");

    public final List<Shown> dialogs = new CopyOnWriteArrayList<>();
    /** The titles of the JOptionPane dialogs shown, in order. */
    public final List<String> titles = new CopyOnWriteArrayList<>();
    /** What JOptionPane.showConfirmDialog answers. */
    public final AtomicInteger confirm = new AtomicInteger(JOptionPane.CLOSED_OPTION);
    /** What JOptionPane.showOptionDialog answers (the option's index). */
    public final AtomicInteger option = new AtomicInteger(JOptionPane.CLOSED_OPTION);
    /** Dialogs shown off the EDT, which they must never be. */
    public final List<String> dialogsOffEdt = new CopyOnWriteArrayList<>();

    /**
     * The stand-ins are registered on the EDT thread itself, and headless AWT ends an idle EDT
     * after a second and starts a new one; this keeps the one they are registered on alive.
     */
    private final javax.swing.Timer keepEdtAlive = new javax.swing.Timer(100, e -> { });
    private MockedStatic<JOptionPane> optionPane;
    private MockedStatic<ErrorUtil> errorUtil;
    private MockedConstruction<InitProgressDialog> progress;

    @SuppressWarnings("rawtypes")
    public DesignerFixture() {
        // A listener, not the default answer, so stubbed calls are recorded too.
        rpc = mock(GitScriptInterface.class, withSettings().defaultAnswer(DesignerFixture::rpcDefault)
                .invocationListeners(report -> recordRpc(((InvocationOnMock) report.getInvocation()).getMethod().getName())));
        // Fresh policy: an earlier test's refusals must not leak into this one.
        doReturn(List.of()).when(rpc).getPolicyRefusals();

        project = mock(DesignableProject.class);
        doReturn(changes).when(project).getChanges();

        ResourceEditor editor = mock(ResourceEditor.class);
        doReturn(openTab).when(editor).getResourcePath();
        tabs = mock(TabbedResourceWorkspace.class);
        doReturn(new ArrayList<>(List.of(editor))).when(tabs).getEditors();
        frame = mock(FakeFrame.class);
        doReturn(new Workspaces(tabs)).when(frame).getWorkspace();

        context = mock(DesignerContext.class);
        doReturn(frame).when(context).getFrame();
        doReturn(project).when(context).getProject();

        DesignerHook.rpc = rpc;
        DesignerHook.context = context;
        DesignerHook.projectName = PROJECT;
        DesignerHook.userName = USER;
        DesignerHook.instance = null;
        PolicyRefusals.refresh();
        rpcCalls.clear();

        Edt.run(() -> {
            keepEdtAlive.start();
            optionPane = mockStatic(JOptionPane.class, this::dialogAnswer);
            errorUtil = mockStatic(ErrorUtil.class, this::dialogAnswer);
            progress = mockConstruction(InitProgressDialog.class);
        });
    }

    private void recordRpc(String name) {
        rpcCalls.add(name);
        if (SwingUtilities.isEventDispatchThread()) {
            rpcOnEdt.add(name);
        }
    }

    private static Object rpcDefault(InvocationOnMock inv) throws Throwable {
        if (inv.getMethod().getReturnType() == Dataset.class) {
            return new BasicDataset();
        }
        return RETURNS_DEFAULTS.answer(inv);
    }

    private Object dialogAnswer(InvocationOnMock inv) throws Throwable {
        String name = inv.getMethod().getName();
        if (!name.startsWith("show")) {
            return RETURNS_DEFAULTS.answer(inv);
        }
        if (!SwingUtilities.isEventDispatchThread()) {
            dialogsOffEdt.add(name);
        }
        dialogs.add(new Shown(name, messageOf(inv.getArguments())));
        Object[] args = inv.getArguments();
        if (args.length > 2 && args[2] instanceof String) {
            titles.add((String) args[2]);
        }
        switch (name) {
            case "showConfirmDialog":
                return confirm.get();
            case "showOptionDialog":
                return option.get();
            default:
                return RETURNS_DEFAULTS.answer(inv);
        }
    }

    /** JOptionPane's message is its second argument; ErrorUtil's is a String or a Throwable. */
    private static String messageOf(Object[] args) {
        if (args.length > 1 && args[0] instanceof java.awt.Component || args.length > 1 && args[0] == null) {
            return String.valueOf(args[1]);
        }
        for (Object a : args) {
            if (a instanceof String) {
                return (String) a;
            }
        }
        for (Object a : args) {
            if (a instanceof Throwable) {
                return String.valueOf(((Throwable) a).getMessage());
            }
        }
        return Arrays.toString(args);
    }

    /** How many progress dialogs were built. */
    public int progressDialogs() {
        return progress.constructed().size();
    }

    /** Dialogs whose message contains {@code text}. */
    public List<Shown> dialogsSaying(String text) {
        List<Shown> out = new ArrayList<>();
        for (Shown s : dialogs) {
            if (s.message() != null && s.message().contains(text)) {
                out.add(s);
            }
        }
        return out;
    }

    /** How many RPCs named {@code method} were made (stubbing calls are not counted). */
    public long calls(String method) {
        return org.mockito.Mockito.mockingDetails(rpc).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals(method)).count();
    }

    /** Marks {@code p} as an unsaved Designer edit. */
    public void unsaved(ResourcePath p) {
        changes.add(ChangeOperation.newDeleteOp(new ResourceSignature(new ResourceId(PROJECT, p), ImmutableBytes.EMPTY)));
    }

    public static ResourcePath path(String p) {
        return new ResourcePath(new ResourceType("com.example", "views"), p);
    }

    /** A dataset from column names and rows. */
    public static Dataset ds(String[] cols, Object[]... rows) {
        Object[][] byColumn = new Object[cols.length][rows.length];
        for (int r = 0; r < rows.length; r++) {
            for (int c = 0; c < cols.length; c++) {
                byColumn[c][r] = rows[r][c];
            }
        }
        List<Class<?>> types = new ArrayList<>();
        for (int c = 0; c < cols.length; c++) {
            types.add(Object.class);
        }
        return new BasicDataset(Arrays.asList(cols), types, byColumn);
    }

    @Override
    public void close() {
        Edt.flush();
        Edt.run(() -> {
            progress.close();
            errorUtil.close();
            optionPane.close();
            keepEdtAlive.stop();
        });
        DesignerHook.instance = null;
    }

    /** The Designer's frame as the module reaches it by reflection. */
    public abstract static class FakeFrame extends Frame {
        public abstract Object getWorkspace();

        public abstract void updateProject();
    }

    /** The Designer's workspace manager as the module reaches it by reflection. */
    public static final class Workspaces {
        private final Object[] workspaces;

        Workspaces(Object... workspaces) {
            this.workspaces = workspaces;
        }

        public int getWorkspaceCount() {
            return workspaces.length;
        }

        public Object getWorkspace(int i) {
            return workspaces[i];
        }
    }
}
