package com.general000.griddeck.ext.tst.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Snapshot of a single team's TST Wireless Computation Network ({@code WirelessDataPacket}).
 */
public final class WirelessComputationEntry {

    public String teamId = "";
    public String teamName = "";
    public String ownerName = "";
    public boolean wirelessEnabled = false;
    public boolean astralArrayActive = false;
    public long latestActivatedAstralArray = 0L;

    public long upload = 0L;
    public long download = 0L;
    public long netHeadroom = 0L;

    public long latestUpload = 0L;
    public long previewUploaded = 0L;
    public long latestDownload = 0L;
    public long previewDownloaded = 0L;

    public boolean hasPosition = false;
    public int dim = 0;
    public int x = 0;
    public int y = 0;
    public int z = 0;

    public void refreshDerived() {
        this.upload = this.latestUpload > 0L ? this.latestUpload : this.previewUploaded;
        this.download = this.latestDownload > 0L ? this.latestDownload : this.previewDownloaded;
        this.netHeadroom = saturatingSub(this.upload, this.download);
        if (this.latestActivatedAstralArray > 0L) {
            this.astralArrayActive = true;
        }
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("teamId", teamId);
        m.put("teamName", teamName);
        m.put("ownerName", ownerName);
        m.put("wirelessEnabled", Boolean.valueOf(wirelessEnabled));
        m.put("astralArrayActive", Boolean.valueOf(astralArrayActive));
        m.put("latestActivatedAstralArray", Long.valueOf(latestActivatedAstralArray));
        m.put("upload", Long.valueOf(upload));
        m.put("download", Long.valueOf(download));
        m.put("netHeadroom", Long.valueOf(netHeadroom));
        m.put("latestUpload", Long.valueOf(latestUpload));
        m.put("previewUploaded", Long.valueOf(previewUploaded));
        m.put("latestDownload", Long.valueOf(latestDownload));
        m.put("previewDownloaded", Long.valueOf(previewDownloaded));
        m.put("hasPosition", Boolean.valueOf(hasPosition));
        if (hasPosition) {
            Map<String, Object> pos = new LinkedHashMap<String, Object>();
            pos.put("dim", Integer.valueOf(dim));
            pos.put("x", Integer.valueOf(x));
            pos.put("y", Integer.valueOf(y));
            pos.put("z", Integer.valueOf(z));
            m.put("controllerPosition", pos);
        } else {
            m.put("controllerPosition", null);
        }
        m.put("dim", Integer.valueOf(dim));
        m.put("x", Integer.valueOf(x));
        m.put("y", Integer.valueOf(y));
        m.put("z", Integer.valueOf(z));
        return m;
    }

    private static long saturatingSub(long a, long b) {
        long r = a - b;
        if (((a ^ b) & (a ^ r)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }
}
