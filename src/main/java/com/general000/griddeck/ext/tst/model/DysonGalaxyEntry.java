package com.general000.griddeck.ext.tst.model;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Snapshot of a single team &times; galaxy Dyson Sphere cell from TST {@code DSP_DataCell}.
 */
public final class DysonGalaxyEntry {

    public String teamId = "";
    public String teamName = "";
    public String ownerName = "";
    public String galaxy = "";
    public String galaxyZh = "";
    public String galaxyEn = "";
    public int galaxyOrder = 99;
    public boolean present = false;

    public long solarSails = 0L;
    public long nodes = 0L;
    public String maxSailCapacity = "0";
    public long solarSailToDelete = 0L;
    public boolean overflowing = false;

    public boolean usingBigInteger = false;
    public String maxPowerPoint = "0";
    public String usedPowerPoint = "0";
    public String availablePowerPoint = "0";
    public String maxPowerPointFormatted = "0";
    public String usedPowerPointFormatted = "0";
    public String availablePowerPointFormatted = "0";
    public double powerUtilPct = 0.0D;

    public static DysonGalaxyEntry emptyFor(String teamId, String teamName, String ownerName,
        TstGalaxyCatalog.GalaxyMeta meta) {
        DysonGalaxyEntry e = new DysonGalaxyEntry();
        e.teamId = teamId != null ? teamId : "";
        e.teamName = teamName != null ? teamName : "";
        e.ownerName = ownerName != null ? ownerName : "";
        e.galaxy = meta.id;
        e.galaxyZh = meta.nameZh;
        e.galaxyEn = meta.nameEn;
        e.galaxyOrder = meta.order;
        e.present = false;
        e.refreshDerived();
        return e;
    }

    /**
     * Recomputes formatted power strings, capacity, overflow flag, and utilization percentage cleanly.
     */
    public void refreshDerived() {
        BigInteger cap = TstGalaxyCatalog.computeMaxSailCapacity(nodes);
        this.maxSailCapacity = cap.toString();
        if (this.solarSailToDelete < 0L) {
            this.solarSailToDelete = 0L;
        }
        this.overflowing = this.solarSailToDelete > 0L;

        BigInteger maxBi = TstGalaxyCatalog.parseBigInt(this.maxPowerPoint);
        BigInteger usedBi = TstGalaxyCatalog.parseBigInt(this.usedPowerPoint);
        BigInteger availBi = TstGalaxyCatalog.parseBigInt(this.availablePowerPoint);
        if (maxBi.signum() < 0) {
            maxBi = BigInteger.ZERO;
        }
        if (usedBi.signum() < 0) {
            usedBi = BigInteger.ZERO;
        }
        if (availBi.signum() < 0) {
            availBi = BigInteger.ZERO;
        }
        this.maxPowerPoint = maxBi.toString();
        this.usedPowerPoint = usedBi.toString();
        this.availablePowerPoint = availBi.toString();
        this.maxPowerPointFormatted = TstGalaxyCatalog.formatBigNumber(maxBi);
        this.usedPowerPointFormatted = TstGalaxyCatalog.formatBigNumber(usedBi);
        this.availablePowerPointFormatted = TstGalaxyCatalog.formatBigNumber(availBi);
        this.powerUtilPct = TstGalaxyCatalog.computeUtilizationPct(usedBi, maxBi);
    }

    public DysonGalaxyEntry copy() {
        DysonGalaxyEntry c = new DysonGalaxyEntry();
        c.teamId = this.teamId;
        c.teamName = this.teamName;
        c.ownerName = this.ownerName;
        c.galaxy = this.galaxy;
        c.galaxyZh = this.galaxyZh;
        c.galaxyEn = this.galaxyEn;
        c.galaxyOrder = this.galaxyOrder;
        c.present = this.present;
        c.solarSails = this.solarSails;
        c.nodes = this.nodes;
        c.maxSailCapacity = this.maxSailCapacity;
        c.solarSailToDelete = this.solarSailToDelete;
        c.overflowing = this.overflowing;
        c.usingBigInteger = this.usingBigInteger;
        c.maxPowerPoint = this.maxPowerPoint;
        c.usedPowerPoint = this.usedPowerPoint;
        c.availablePowerPoint = this.availablePowerPoint;
        c.maxPowerPointFormatted = this.maxPowerPointFormatted;
        c.usedPowerPointFormatted = this.usedPowerPointFormatted;
        c.availablePowerPointFormatted = this.availablePowerPointFormatted;
        c.powerUtilPct = this.powerUtilPct;
        return c;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("teamId", teamId);
        m.put("teamName", teamName);
        m.put("ownerName", ownerName);
        m.put("galaxy", galaxy);
        m.put("galaxyZh", galaxyZh);
        m.put("galaxyEn", galaxyEn);
        m.put("galaxyOrder", Integer.valueOf(galaxyOrder));
        m.put("present", Boolean.valueOf(present));
        m.put("solarSails", Long.valueOf(solarSails));
        m.put("nodes", Long.valueOf(nodes));
        m.put("maxSailCapacity", maxSailCapacity);
        m.put("solarSailToDelete", Long.valueOf(solarSailToDelete));
        m.put("overflowing", Boolean.valueOf(overflowing));
        m.put("usingBigInteger", Boolean.valueOf(usingBigInteger));
        m.put("maxPowerPoint", maxPowerPoint);
        m.put("usedPowerPoint", usedPowerPoint);
        m.put("availablePowerPoint", availablePowerPoint);
        m.put("maxPowerPointFormatted", maxPowerPointFormatted);
        m.put("usedPowerPointFormatted", usedPowerPointFormatted);
        m.put("availablePowerPointFormatted", availablePowerPointFormatted);
        m.put("powerUtilPct", Double.valueOf(powerUtilPct));
        return m;
    }
}
