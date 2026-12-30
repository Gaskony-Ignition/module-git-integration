package com.operametrix.ignition.git;

import com.inductiveautomation.ignition.client.icons.VectorIcons;
import com.inductiveautomation.ignition.common.Dataset;
import com.inductiveautomation.ignition.designer.gui.CommonUI;

import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;

/**
 * Designer popup dialog for managing git remotes.
 * CardLayout-based with two cards:
 *   Card 1 "List" — table of remotes with header + icon for Add; right-click for Edit/Remove; double-click for Edit
 *   Card 2 "Form" — add/edit remote with URL and credential dropdown
 */
public class RemotesPopup extends JDialog {

    private static final String CARD_LIST = "List";
    private static final String CARD_FORM = "Form";

    private CardLayout cardLayout;
    private JPanel cardPanel;

    // List card
    private DefaultTableModel tableModel;
    private JTable remotesTable;

    // Form card
    private boolean formIsEdit;
    private JTextField nameField;
    private JTextField urlField;
    private JLabel authTypeLabel;

    // Credential dropdown
    private JPanel credentialPanel;
    private JComboBox<String> credentialDropdown;
    private JButton configureCredentialsButton;
    private List<Long> credentialIds = new ArrayList<>();
    /** Which kind the dropdown lists; an SSH key's id means nothing to the HTTPS list. */
    private Boolean dropdownIsHttps;
    private Dataset savedSshKeys;
    private Dataset savedHttpsCreds;

    public RemotesPopup(Component parent) {
        super(SwingUtilities.getWindowAncestor(parent));
        setTitle("Manage Remotes");
        setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        setContentPane(buildUI());

        pack();
        setVisible(true);

        CommonUI.centerComponent(this, parent);
        toFront();
    }

    private JPanel buildUI() {
        JPanel main = new JPanel(new BorderLayout(5, 5));
        main.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        cardLayout = new CardLayout();
        cardPanel = new JPanel(cardLayout);

        cardPanel.add(buildListCard(), CARD_LIST);
        cardPanel.add(buildFormCard(), CARD_FORM);

        main.add(cardPanel, BorderLayout.CENTER);

        return main;
    }

    // ── Card 1: List ───────────────────────────────────────────────────

    private JPanel buildListCard() {
        JPanel panel = new JPanel(new BorderLayout(5, 5));

        // Header: title + add icon
        JButton addBtn = buildIconButton(VectorIcons.get("add"), "Add Remote", e -> showFormForAdd());
        panel.add(buildSectionHeader("Configured Remotes", addBtn), BorderLayout.NORTH);

        // Table
        tableModel = new DefaultTableModel(new String[]{"Name", "Repository URL"}, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        remotesTable = new JTable(tableModel);
        remotesTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        remotesTable.getColumnModel().getColumn(0).setPreferredWidth(100);
        remotesTable.getColumnModel().getColumn(1).setPreferredWidth(350);

        // Double-click → Edit
        remotesTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    if (remotesTable.getSelectedRow() >= 0) {
                        showFormForEdit();
                    }
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                handlePopup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                handlePopup(e);
            }

            private void handlePopup(MouseEvent e) {
                if (!e.isPopupTrigger()) {
                    return;
                }
                int row = remotesTable.rowAtPoint(e.getPoint());
                if (row < 0) {
                    return;
                }
                remotesTable.setRowSelectionInterval(row, row);

                JPopupMenu menu = new JPopupMenu();
                JMenuItem editItem = new JMenuItem("Edit");
                editItem.addActionListener(a -> showFormForEdit());
                menu.add(editItem);
                menu.addSeparator();
                JMenuItem removeItem = new JMenuItem("Remove");
                removeItem.setForeground(new Color(0xCC0000));
                removeItem.addActionListener(a -> handleRemove());
                menu.add(removeItem);
                menu.show(remotesTable, e.getX(), e.getY());
            }
        });

        JScrollPane scrollPane = new JScrollPane(remotesTable);
        scrollPane.setPreferredSize(new Dimension(500, 150));
        panel.add(scrollPane, BorderLayout.CENTER);

        return panel;
    }

    private JPanel buildSectionHeader(String title, JButton... trailingButtons) {
        JPanel header = new JPanel(new BorderLayout());
        header.setBorder(BorderFactory.createEmptyBorder(4, 0, 4, 0));

        JLabel label = new JLabel(title);
        label.setFont(label.getFont().deriveFont(Font.BOLD));
        header.add(label, BorderLayout.WEST);

        JPanel buttonBox = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        buttonBox.setOpaque(false);
        for (JButton btn : trailingButtons) {
            buttonBox.add(btn);
        }
        header.add(buttonBox, BorderLayout.EAST);

        return header;
    }

    private JButton buildIconButton(Icon icon, String tooltip, java.awt.event.ActionListener action) {
        JButton button = new JButton(icon);
        button.setToolTipText(tooltip);
        button.setContentAreaFilled(false);
        button.setBorderPainted(false);
        button.setFocusPainted(false);
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.setMargin(new Insets(2, 2, 2, 2));
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                button.setContentAreaFilled(true);
                button.setBorderPainted(true);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.setContentAreaFilled(false);
                button.setBorderPainted(false);
            }
        });
        button.addActionListener(action);
        return button;
    }

    // ── Card 2: Form ───────────────────────────────────────────────────

    private JPanel buildFormCard() {
        JPanel main = new JPanel(new BorderLayout(5, 5));

        JPanel formPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 5, 4, 5);
        gbc.anchor = GridBagConstraints.WEST;

        // Name
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        formPanel.add(new JLabel("Name:"), gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        nameField = new JTextField(15);
        formPanel.add(nameField, gbc);

        // URL
        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        formPanel.add(new JLabel("Repository URL:"), gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        urlField = new JTextField(30);
        urlField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                updateFormAuthType();
            }
            @Override
            public void removeUpdate(DocumentEvent e) {
                updateFormAuthType();
            }
            @Override
            public void changedUpdate(DocumentEvent e) {
                updateFormAuthType();
            }
        });
        formPanel.add(urlField, gbc);

        // Auth type label
        gbc.gridx = 0;
        gbc.gridy = 2;
        gbc.gridwidth = 3;
        authTypeLabel = new JLabel();
        authTypeLabel.setFont(authTypeLabel.getFont().deriveFont(Font.BOLD));
        authTypeLabel.setForeground(new Color(0, 128, 0));
        authTypeLabel.setVisible(false);
        formPanel.add(authTypeLabel, gbc);

        // Credential dropdown + Configure button
        credentialPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        credentialPanel.add(new JLabel("Credential:"));
        credentialDropdown = new JComboBox<>();
        credentialDropdown.setPreferredSize(new Dimension(280, 25));
        credentialPanel.add(credentialDropdown);
        configureCredentialsButton = new JButton("Configure...");
        configureCredentialsButton.setMnemonic(KeyEvent.VK_C);
        configureCredentialsButton.addActionListener(e -> onConfigureCredentials());
        credentialPanel.add(configureCredentialsButton);
        credentialPanel.setVisible(false);

        gbc.gridx = 0;
        gbc.gridy = 3;
        gbc.gridwidth = 3;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        formPanel.add(credentialPanel, gbc);

        main.add(formPanel, BorderLayout.CENTER);

        // Buttons
        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 5));

        JButton backBtn = new JButton("Back");
        backBtn.setMnemonic(KeyEvent.VK_B);
        backBtn.addActionListener(e -> showCard(CARD_LIST));

        JButton saveBtn = new JButton("Save");
        saveBtn.setMnemonic(KeyEvent.VK_S);
        saveBtn.setBackground(new Color(71, 137, 199));
        saveBtn.setForeground(Color.WHITE);
        saveBtn.addActionListener(e -> handleSave());

        buttonPanel.add(backBtn);
        buttonPanel.add(saveBtn);

        main.add(buttonPanel, BorderLayout.SOUTH);

        return main;
    }

    private void updateFormAuthType() {
        String url = urlField.getText().trim().toLowerCase();
        boolean hasUrl = !url.isEmpty();
        boolean isHttps = url.startsWith("http");

        authTypeLabel.setVisible(hasUrl);
        authTypeLabel.setText(isHttps ? "HTTPS" : "SSH");

        credentialPanel.setVisible(hasUrl);
        if (hasUrl) {
            populateCredentialDropdown(isHttps);
        }

        pack();
        revalidate();
        repaint();
    }

    private void populateCredentialDropdown(boolean isHttps) {
        dropdownIsHttps = fillCredentials(credentialDropdown, credentialIds, dropdownIsHttps, isHttps,
                savedSshKeys, savedHttpsCreds);
    }

    /**
     * Lists the saved credentials of one kind in {@code dropdown}, their ids in {@code ids}.
     * Static so it can be tested without building the dialog; returns the kind now listed.
     */
    static Boolean fillCredentials(JComboBox<String> dropdown, List<Long> ids, Boolean listedHttps,
                                   boolean isHttps, Dataset sshKeys, Dataset httpsCreds) {
        // Rebuilt on every keystroke in the URL: keep the user's pick rather than jump to the first.
        int was = dropdown.getSelectedIndex();
        long keep = Boolean.valueOf(isHttps).equals(listedHttps) && was >= 0 && was < ids.size()
                ? ids.get(was) : 0;
        dropdown.removeAllItems();
        ids.clear();

        if (isHttps && httpsCreds != null) {
            for (int i = 0; i < httpsCreds.getRowCount(); i++) {
                String host = (String) httpsCreds.getValueAt(i, "hostPattern");
                String user = (String) httpsCreds.getValueAt(i, "userName");
                dropdown.addItem(host + " (" + user + ")");
                ids.add(((Number) httpsCreds.getValueAt(i, "id")).longValue());
            }
        } else if (!isHttps && sshKeys != null) {
            for (int i = 0; i < sshKeys.getRowCount(); i++) {
                String keyName = (String) sshKeys.getValueAt(i, "keyName");
                dropdown.addItem(keyName);
                ids.add(((Number) sshKeys.getValueAt(i, "id")).longValue());
            }
        }

        if (ids.isEmpty()) {
            dropdown.addItem("(no credentials configured)");
        } else if (ids.indexOf(keep) >= 0) {
            dropdown.setSelectedIndex(ids.indexOf(keep));
        }
        return isHttps;
    }

    /**
     * Re-populate the credential dropdown from the current saved credentials.
     * Call after updating credentials via UserCredentialsPopup.
     */
    public void refreshCredentialDropdown() {
        String url = urlField.getText().trim().toLowerCase();
        if (!url.isEmpty()) {
            populateCredentialDropdown(url.startsWith("http"));
        }
    }

    // ── Navigation ─────────────────────────────────────────────────────

    private void showCard(String name) {
        cardLayout.show(cardPanel, name);
        pack();
        revalidate();
        repaint();
    }

    private void showFormForAdd() {
        formIsEdit = false;
        dropdownIsHttps = null;
        nameField.setText("");
        nameField.setEnabled(true);
        urlField.setText("");
        authTypeLabel.setVisible(false);
        credentialPanel.setVisible(false);
        showCard(CARD_FORM);
    }

    private void showFormForEdit() {
        int row = remotesTable.getSelectedRow();
        if (row < 0) {
            return;
        }
        formIsEdit = true;
        dropdownIsHttps = null;
        String name = (String) tableModel.getValueAt(row, 0);
        String url = (String) tableModel.getValueAt(row, 1);
        nameField.setText(name);
        nameField.setEnabled(false);
        urlField.setText(url);
        updateFormAuthType();
        preselectSavedCredential(name, url.toLowerCase().startsWith("http"));
        showCard(CARD_FORM);
    }

    /** Select the dropdown entry matching the credential currently saved for this remote. */
    private void preselectSavedCredential(String remoteName, boolean isHttps) {
        long savedId = getSavedCredentialId(remoteName, isHttps);
        if (savedId <= 0) {
            return;
        }
        int idx = credentialIds.indexOf(savedId);
        if (idx >= 0) {
            credentialDropdown.setSelectedIndex(idx);
        }
    }

    // ── Actions ────────────────────────────────────────────────────────

    private void handleSave() {
        String name = nameField.getText().trim();
        String url = urlField.getText().trim();

        if (name.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Remote name is required.",
                    "Validation Error", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (url.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Repository URL is required.",
                    "Validation Error", JOptionPane.WARNING_MESSAGE);
            return;
        }

        // Check for duplicate name on add
        if (!formIsEdit) {
            for (int i = 0; i < tableModel.getRowCount(); i++) {
                if (name.equals(tableModel.getValueAt(i, 0))) {
                    JOptionPane.showMessageDialog(this, "A remote named '" + name + "' already exists.",
                            "Validation Error", JOptionPane.WARNING_MESSAGE);
                    return;
                }
            }
        }

        int selectedIdx = credentialDropdown.getSelectedIndex();
        long selectedCredId = selectedIdx >= 0 && selectedIdx < credentialIds.size()
                ? credentialIds.get(selectedIdx) : 0;
        boolean isHttps = url.toLowerCase().startsWith("http");

        boolean saved = formIsEdit ? onEditRemote(name, url) : onAddRemote(name, url);

        long[] attach = credentialToAttach(saved, isHttps, selectedCredId);
        if (attach != null) {
            onSavedCredentialSelected(name, attach[0], attach[1]);
        }
    }

    /**
     * The (SSH key id, HTTPS credential id) to associate after Save, or null for none: only with a
     * remote the gateway accepted. Static so it can be tested without building the dialog.
     */
    static long[] credentialToAttach(boolean saved, boolean isHttps, long selectedCredId) {
        if (!saved || selectedCredId <= 0) {
            return null;
        }
        return isHttps ? new long[] {0, selectedCredId} : new long[] {selectedCredId, 0};
    }

    private void handleRemove() {
        int row = remotesTable.getSelectedRow();
        if (row < 0) {
            return;
        }
        String name = (String) tableModel.getValueAt(row, 0);
        int confirm = JOptionPane.showConfirmDialog(this,
                "Remove remote '" + name + "'?", "Confirm Remove",
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (confirm == JOptionPane.YES_OPTION) {
            onRemoveRemote(name);
        }
    }

    // ── Data ───────────────────────────────────────────────────────────

    /**
     * Populate the remotes table from a Dataset with columns [name, url].
     * Returns to the list card.
     */
    public void setData(Dataset remotes) {
        tableModel.setRowCount(0);
        if (remotes != null) {
            for (int i = 0; i < remotes.getRowCount(); i++) {
                tableModel.addRow(new Object[]{
                        remotes.getValueAt(i, "name"),
                        remotes.getValueAt(i, "url")
                });
            }
        }
        showCard(CARD_LIST);
    }

    /**
     * Provide the user's saved credentials for populating the dropdown.
     * Call this before showing the form card.
     */
    public void setSavedCredentials(Dataset sshKeys, Dataset httpsCreds) {
        this.savedSshKeys = sshKeys;
        this.savedHttpsCreds = httpsCreds;
    }

    // ── Callbacks ──────────────────────────────────────────────────────

    /** True when the gateway added it. */
    public boolean onAddRemote(String name, String url) {
        return false;
    }

    /** True when the gateway changed it. */
    public boolean onEditRemote(String name, String newUrl) {
        return false;
    }

    public void onRemoveRemote(String name) {
    }

    public void onRefresh() {
    }

    /** Called when the user selects a saved credential for a remote. */
    public void onSavedCredentialSelected(String remoteName, long sshKeyId, long httpsCredentialId) {
    }

    /** Returns the credential id (SSH key or HTTPS credential) currently saved for the remote, or 0. */
    public long getSavedCredentialId(String remoteName, boolean isHttps) {
        return 0;
    }

    /** Called when the user clicks "Configure..." to open the User Credentials popup. */
    public void onConfigureCredentials() {
    }
}
