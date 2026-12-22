package com.general000.griddeck.ext.social.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Metadata record for an authenticated shared screenshot stored in {@code ctx.dataDir()/screenshots/}.
 * Indexed in {@code ctx.dataDir()/screenshots-index.json}.
 */
public final class ScreenshotMeta {

    public String id = "";
    public String filename = "";
    public String mimeType = "image/png";
    public String sender = "";
    public long uploadedAt = 0L;
    public long sizeBytes = 0L;
    public String ext = "png";

    public ScreenshotMeta() {}

    public ScreenshotMeta(String id, String filename, String mimeType, String sender, long uploadedAt,
        long sizeBytes, String ext) {
        this.id = id != null ? id : "";
        this.filename = filename != null ? filename : "";
        this.mimeType = mimeType != null ? mimeType : "image/png";
        this.sender = sender != null ? sender : "";
        this.uploadedAt = uploadedAt;
        this.sizeBytes = Math.max(0L, sizeBytes);
        this.ext = ext != null ? ext : "png";
    }

    public ScreenshotMeta copy() {
        return new ScreenshotMeta(
            this.id,
            this.filename,
            this.mimeType,
            this.sender,
            this.uploadedAt,
            this.sizeBytes,
            this.ext);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("filename", filename != null ? filename : "");
        m.put("mimeType", mimeType != null ? mimeType : "image/png");
        m.put("sender", sender != null ? sender : "");
        m.put("uploadedAt", Long.valueOf(uploadedAt));
        m.put("sizeBytes", Long.valueOf(sizeBytes));
        m.put("ext", ext != null ? ext : "png");
        return m;
    }
}
