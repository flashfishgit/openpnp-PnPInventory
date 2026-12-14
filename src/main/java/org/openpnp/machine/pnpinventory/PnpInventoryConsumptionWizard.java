package org.openpnp.machine.pnpinventory;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import org.openpnp.gui.support.AbstractConfigurationWizard;
import org.openpnp.model.Configuration;
import org.openpnp.spi.Actuator;
import org.openpnp.util.UiUtils;

/** Compact accounting tab; the inherited feeder tab owns all pickup and vision settings. */
@SuppressWarnings("serial")
public class PnpInventoryConsumptionWizard extends AbstractConfigurationWizard {
    private final PnpInventoryConsumption consumption;
    private final org.openpnp.spi.Feeder feederOwner;
    private final JComboBox<PnpInventoryActuator> actuator = new JComboBox<>();
    private final JTextField container = new JTextField(30);
    private final JLabel status = PnpInventoryUi.status();
    private final JButton sync = new JButton("Sync component");
    private final JButton retry = new JButton("Retry notification");
    private final JButton picked = new JButton("Confirm picked");
    private final JButton notPicked = new JButton("Confirm not picked");
    private final JButton check = new JButton("Check status");

    public PnpInventoryConsumptionWizard(PnpInventoryPassiveFeeder feeder) {
        consumption = feeder.getInventoryConsumption();
        feederOwner = (org.openpnp.spi.Feeder) feeder;
        actuator.addItem(null);
        for (Actuator candidate : Configuration.get().getMachine().getActuators()) {
            if (candidate instanceof PnpInventoryActuator) { actuator.addItem((PnpInventoryActuator) candidate); }
        }
        actuator.setPreferredSize(new java.awt.Dimension(250, actuator.getPreferredSize().height));
        JPanel form = PnpInventoryUi.form();
        PnpInventoryUi.row(form, "API actuator", actuator);
        PnpInventoryUi.row(form, "Container UUID", container);
        container.setToolTipText("The PnPInventory container holding this strip or these loose components.");
        PnpInventoryUi.row(form, "", PnpInventoryUi.buttons(sync, check));
        PnpInventoryUi.row(form, "Status", status);
        PnpInventoryUi.row(form, "Recovery", PnpInventoryUi.buttons(retry));
        PnpInventoryUi.row(form, "Uncertain pickup", PnpInventoryUi.buttons(picked, notPicked));
        PnpInventoryUi.row(form, "", new JLabel("Use the standard Feed/Pick toolbar. Only a successful pick consumes stock."));
        retry.setEnabled(false);
        picked.setEnabled(false);
        notPicked.setEnabled(false);
        sync.addActionListener(e -> execute(() -> consumption.syncComponent()));
        check.addActionListener(e -> execute(() -> { }));
        retry.addActionListener(e -> execute(consumption::flush));
        picked.addActionListener(e -> {
            if (JOptionPane.showConfirmDialog(this, "Confirm one component was removed from this container.",
                    "Resolve pickup", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                execute(() -> {
                    consumption.picked();
                    consumption.flush();
                });
            }
        });
        notPicked.addActionListener(e -> {
            if (JOptionPane.showConfirmDialog(this, "Confirm no component was removed from this container.",
                    "Resolve pickup", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                execute(consumption::notPicked);
            }
        });
        contentPanel.setLayout(new java.awt.BorderLayout());
        contentPanel.add(form, java.awt.BorderLayout.NORTH);
    }

    private void execute(UiUtils.Thrunnable action) {
        UiUtils.messageBoxOnException(() -> {
            applyAction.actionPerformed(null);
            busy(true);
            UiUtils.submitUiMachineTask(() -> {
                action.thrun();
                return consumption.status();
            }, state -> {
                busy(false);
                status.setText("none".equals(state) ? "No pending pickup" : state);
                if (org.openpnp.gui.MainFrame.get() != null) {
                    org.openpnp.gui.MainFrame.get().getFeedersTab().refresh(feederOwner);
                }
                retry.setEnabled("consumed".equals(state));
                picked.setEnabled("picking".equals(state));
                notPicked.setEnabled("picking".equals(state));
            }, failure -> {
                busy(false);
                status.setText("Check status after resolving the error");
                UiUtils.showError(failure);
            }, true);
        });
    }

    private void busy(boolean value) {
        sync.setEnabled(!value);
        check.setEnabled(!value);
        actuator.setEnabled(!value);
        container.setEnabled(!value);
        retry.setEnabled(false);
        picked.setEnabled(false);
        notPicked.setEnabled(false);
    }

    @Override public void createBindings() {
        addWrappedBinding(consumption, "inventoryActuator", actuator, "selectedItem");
        addWrappedBinding(consumption, "containerId", container, "text");
    }
}
