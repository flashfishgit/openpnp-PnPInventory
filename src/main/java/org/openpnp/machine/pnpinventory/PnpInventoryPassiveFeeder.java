package org.openpnp.machine.pnpinventory;

/** A locally picked feeder whose inventory is reported only after a verified pickup. */
public interface PnpInventoryPassiveFeeder {
    PnpInventoryConsumption getInventoryConsumption();
}
