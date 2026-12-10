package com.operametrix.ignition.git;

import javax.swing.AbstractButton;
import java.awt.Component;
import java.awt.Container;
import java.util.ArrayList;
import java.util.List;

/** Finding components inside a panel built for real. Call on the EDT. */
public final class Swing {

    private Swing() {
    }

    public static <T> List<T> all(Container root, Class<T> type) {
        List<T> out = new ArrayList<>();
        collect(root, type, out);
        return out;
    }

    public static <T> T one(Container root, Class<T> type) {
        List<T> found = all(root, type);
        if (found.size() != 1) {
            throw new AssertionError("expected one " + type.getSimpleName() + ", found " + found.size());
        }
        return found.get(0);
    }

    /** The button whose text or tooltip starts with {@code name}. */
    public static AbstractButton button(Container root, String name) {
        for (AbstractButton b : all(root, AbstractButton.class)) {
            if ((b.getText() != null && b.getText().startsWith(name))
                    || (b.getToolTipText() != null && b.getToolTipText().startsWith(name))) {
                return b;
            }
        }
        throw new AssertionError("no button " + name);
    }

    private static <T> void collect(Component c, Class<T> type, List<T> out) {
        if (type.isInstance(c)) {
            out.add(type.cast(c));
        }
        if (c instanceof Container) {
            for (Component child : ((Container) c).getComponents()) {
                collect(child, type, out);
            }
        }
    }
}
