package com.general000.griddeck.ext.rts.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.ContractCallContext;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.ext.rts.model.RtsMarkerInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Per-save persistent store for RTS tactical markers &amp; planning zones ({@code <worldDir>/data/griddeck_rts_markers.json}),
 * also exposed to future extensions (e.g. {@code ext.vehicle} VEH-1) via host-verified contract {@code rts.marker.v1}.
 */
public final class RtsMarkerStore {

    public static final int MAX_MARKERS_PER_SAVE = 128;

    private static final class FilePayload {
        int schemaVersion = 1;
        List<RtsMarkerInfo> markers = new ArrayList<RtsMarkerInfo>();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Logger log;
    private final Map<String, RtsMarkerInfo> markers = new LinkedHashMap<String, RtsMarkerInfo>();
    private File file;

    public RtsMarkerStore(File saveDataDir, Logger log) {
        this.log = log;
        this.file = saveDataDir != null ? new File(saveDataDir, "griddeck_rts_markers.json") : null;
        load();
    }

    public synchronized List<RtsMarkerInfo> list(Integer dimFilter, String anchorIdFilter) {
        List<RtsMarkerInfo> out = new ArrayList<RtsMarkerInfo>();
        for (RtsMarkerInfo m : markers.values()) {
            if (dimFilter != null && m.dim != dimFilter.intValue()) continue;
            if (anchorIdFilter != null && !anchorIdFilter.isEmpty()
                && m.anchorId != null && !m.anchorId.isEmpty() && !anchorIdFilter.equals(m.anchorId)) {
                continue;
            }
            out.add(m);
        }
        return Collections.unmodifiableList(out);
    }

    public synchronized RtsMarkerInfo upsert(RtsMarkerInfo req, String callerUser, String callerExt, boolean isOp) {
        if (req == null) throw new IllegalArgumentException("标记数据不能为空");
        String kind = normalizeKind(req.kind);
        if (kind == null) throw new IllegalArgumentException("无效标记类型（仅支持 rally / alert / zone）");
        if (req.y < RtsGeometry.MIN_Y || req.y > RtsGeometry.MAX_Y) {
            throw new IllegalArgumentException("Y 坐标必须在 0..255 范围内");
        }

        String id = (req.id != null && !req.id.trim().isEmpty())
            ? req.id.trim()
            : ("mk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));

        RtsMarkerInfo existing = markers.get(id);
        if (existing != null) {
            boolean ownerMatches = existing.owner != null && existing.owner.equalsIgnoreCase(callerUser);
            boolean extMatches = existing.ownerExt != null && existing.ownerExt.equals(callerExt);
            if (!isOp && !ownerMatches && !extMatches) {
                throw new SecurityException("仅标记创建者或 OP 可修改此战术标记");
            }
        } else if (markers.size() >= MAX_MARKERS_PER_SAVE) {
            throw new IllegalArgumentException("当前存档战术标记数量已达上限 (" + MAX_MARKERS_PER_SAVE + ")");
        }

        RtsMarkerInfo saved = new RtsMarkerInfo();
        saved.id = id;
        saved.anchorId = req.anchorId != null ? req.anchorId.trim() : "";
        saved.kind = kind;
        saved.name = (req.name != null && !req.name.trim().isEmpty())
            ? truncate(req.name.trim(), 40)
            : defaultName(kind);
        saved.color = sanitizeColor(req.color, kind);
        saved.dim = req.dim;
        saved.x = req.x;
        saved.y = req.y;
        saved.z = req.z;
        saved.x2 = "zone".equals(kind) ? req.x2 : req.x;
        saved.z2 = "zone".equals(kind) ? req.z2 : req.z;
        saved.radius = Math.max(0, Math.min(64, req.radius));
        saved.owner = existing != null ? existing.owner : (callerUser != null ? callerUser : "");
        saved.ownerExt = existing != null ? existing.ownerExt : (callerExt != null ? callerExt : "rts");
        saved.createdAt = existing != null ? existing.createdAt : System.currentTimeMillis();

        markers.put(id, saved);
        save();
        return saved;
    }

    public synchronized boolean delete(String id, String callerUser, String callerExt, boolean isOp) {
        if (id == null || id.trim().isEmpty()) return false;
        RtsMarkerInfo existing = markers.get(id.trim());
        if (existing == null) return false;
        boolean ownerMatches = existing.owner != null && existing.owner.equalsIgnoreCase(callerUser);
        boolean extMatches = existing.ownerExt != null && existing.ownerExt.equals(callerExt);
        if (!isOp && !ownerMatches && !extMatches) {
            throw new SecurityException("仅标记创建者或 OP 可删除此战术标记");
        }
        markers.remove(id.trim());
        save();
        return true;
    }

    /** Public host-verified cross-extension contract handler for {@code rts.marker.v1}. */
    public synchronized ContractResult handleContract(ContractCallContext callCtx, Object payloadObj) {
        String callerExt = callCtx != null ? callCtx.callerExtId() : null;
        if (callerExt == null || callerExt.trim().isEmpty()) {
            return ContractResult.error("unauthorized", "缺少宿主可信 callerExtId");
        }
        if (!(payloadObj instanceof Map)) {
            return ContractResult.error("bad_request", "请求负载必须为对象 Map");
        }
        Map<?, ?> p = (Map<?, ?>) payloadObj;
        String action = str(p, "action");
        if ("list".equals(action)) {
            Integer dim = optInt(p, "dim");
            String anchorId = str(p, "anchorId");
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("markers", list(dim, anchorId));
            return ContractResult.ok(out);
        }
        if ("upsert".equals(action)) {
            Integer dim = optInt(p, "dim");
            Integer x = optInt(p, "x");
            Integer y = optInt(p, "y");
            Integer z = optInt(p, "z");
            if (dim == null || x == null || y == null || z == null) {
                return ContractResult.error("bad_request", "upsert 必须提供 dim/x/y/z");
            }
            RtsMarkerInfo m = new RtsMarkerInfo();
            m.id = str(p, "id");
            m.anchorId = str(p, "anchorId");
            m.kind = str(p, "kind");
            m.name = str(p, "name");
            m.color = str(p, "color");
            m.dim = dim.intValue();
            m.x = x.intValue();
            m.y = y.intValue();
            m.z = z.intValue();
            Integer x2 = optInt(p, "x2");
            Integer z2 = optInt(p, "z2");
            Integer rad = optInt(p, "radius");
            m.x2 = x2 != null ? x2.intValue() : m.x;
            m.z2 = z2 != null ? z2.intValue() : m.z;
            m.radius = rad != null ? rad.intValue() : 4;
            try {
                RtsMarkerInfo saved = upsert(m, callerExt, callerExt, false);
                return ContractResult.ok(saved);
            } catch (SecurityException se) {
                return ContractResult.error("forbidden", se.getMessage());
            } catch (IllegalArgumentException iae) {
                return ContractResult.error("bad_request", iae.getMessage());
            }
        }
        if ("remove".equals(action)) {
            String id = str(p, "id");
            if (id == null || id.isEmpty()) return ContractResult.error("bad_request", "缺少 id");
            try {
                boolean removed = delete(id, callerExt, callerExt, false);
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("removed", Boolean.valueOf(removed));
                return ContractResult.ok(out);
            } catch (SecurityException se) {
                return ContractResult.error("forbidden", se.getMessage());
            }
        }
        return ContractResult.error("bad_request", "未知 action: " + action);
    }

    private void load() {
        markers.clear();
        if (file == null || !file.isFile()) return;
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            FilePayload fp = GSON.fromJson(r, FilePayload.class);
            if (fp != null && fp.markers != null) {
                for (RtsMarkerInfo m : fp.markers) {
                    if (m != null && m.id != null && !m.id.isEmpty()) {
                        markers.put(m.id, m);
                    }
                }
            }
        } catch (Exception e) {
            if (log != null) log.warn("[ext.rts] Failed to load markers file: {}", e.getMessage());
        }
    }

    private void save() {
        if (file == null) return;
        FilePayload fp = new FilePayload();
        fp.markers = new ArrayList<RtsMarkerInfo>(markers.values());
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(fp, w);
        } catch (Exception e) {
            if (log != null) log.warn("[ext.rts] Failed to save markers tmp: {}", e.getMessage());
            return;
        }
        if (file.exists() && !file.delete()) {
            writeDirect(fp);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            writeDirect(fp);
            tmp.delete();
        }
    }

    private void writeDirect(FilePayload fp) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            GSON.toJson(fp, w);
        } catch (Exception e) {
            if (log != null) log.warn("[ext.rts] Failed to save markers: {}", e.getMessage());
        }
    }

    private static String normalizeKind(String k) {
        if (k == null) return "rally";
        String s = k.trim().toLowerCase();
        if ("rally".equals(s) || "alert".equals(s) || "zone".equals(s)) return s;
        return null;
    }

    private static String defaultName(String kind) {
        if ("alert".equals(kind)) return "警报标记";
        if ("zone".equals(kind)) return "战术规划区";
        return "集结点";
    }

    private static String sanitizeColor(String c, String kind) {
        if (c != null && c.matches("^#[0-9a-fA-F]{6}$")) return c;
        if ("alert".equals(kind)) return "#ef4444";
        if ("zone".equals(kind)) return "#a855f7";
        return "#22d3ee";
    }

    private static String str(Map<?, ?> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static Integer optInt(Map<?, ?> m, String k) {
        Object v = m.get(k);
        return v instanceof Number ? Integer.valueOf(((Number) v).intValue()) : null;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
