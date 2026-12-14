package org.openpnp.machine.pnpinventory;

import org.openpnp.gui.support.PropertySheetWizardAdapter;
import org.openpnp.machine.reference.feeder.AdvancedLoosePartFeeder;
import org.openpnp.spi.Nozzle;
import org.simpleframework.xml.Element;

/** Original pickup/vision implementation with separate durable container accounting. */
public class PnpInventoryAdvancedLoosePartFeeder extends AdvancedLoosePartFeeder implements PnpInventoryPassiveFeeder {
    @Element(required = false)
    private PnpInventoryConsumption inventoryConsumption = new PnpInventoryConsumption();

    @Override public PnpInventoryConsumption getInventoryConsumption() {
        return inventoryConsumption.attach(this);
    }

    @Override public void feed(Nozzle nozzle) throws Exception {
        getInventoryConsumption().checkReady();
        super.feed(nozzle);
    }

    @Override public PropertySheet[] getPropertySheets() {
        return new PropertySheet[] {
                new PropertySheetWizardAdapter(getConfigurationWizard(), "Configuration"),
                new PropertySheetWizardAdapter(new PnpInventoryConsumptionWizard(this), "PnPInventory")};
    }

    // Physical take-back requires a separate confirmed inventory return contract.
    @Override public boolean canTakeBackPart() { return false; }
}
