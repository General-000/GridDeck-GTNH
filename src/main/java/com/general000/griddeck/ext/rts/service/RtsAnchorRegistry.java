package com.general000.griddeck.ext.rts.service;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import com.general000.griddeck.core.spi.ContractCallContext;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;

/**
 * Unified anchor registry powering fixed RTS command nodes ({@code fixed:<id>}) and the public cross-extension
 * contract {@code rts.anchor.v1} for external mobile anchors ({@code mobile:<callerExtId>:<id>}).
 * <p>
 * Security & correctness invariants (D2-B, H15, H16):
 * <ul>
 *   <li>Uses host-verified {@link ContractCallContext#callerExtId()} (never trusts payload-supplied {@code ownerExt}).</li>
 *   <li>Fixed and mobile namespaces ({@code fixed:} vs {@code mobile:<callerExtId>:}) are strictly disjoint.</li>
 *   <li>Requires {@code callerExtId} + high-entropy {@code leaseToken} + {@code generation} + strictly monotonic
 *       {@code updateSeq} on {@code update}/{@code unregister}.</li>
 *   <li>Uses monotonic {@code System.nanoTime()} (injectable for unit tests) for TTL expiration (default 30s, max 120s);
 *       expired or unregistered leases can NEVER be resurrected.</li>
 *   <li>Mobile anchors NEVER force-load chunks ({@code hasChunkLoader = false}).</li>
 * </ul>
 */
public final class RtsAnchorRegistry {

    public static final String FIXED_PREFIX = "fixed:";
    public static final String MOBILE_PREFIX = "mobile:";

    public static final long DEFAULT_TTL_MS = 30_000L;
    public static final long MIN_TTL_MS = 1_000L;
    public static final long MAX_TTL_MS = 120_000L;
    public static final int MAX_MOBILE_PER_EXT = 16;
    public static final int MAX_MOBILE_GLOBAL = 64;

    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9_\\-]{1,48}$");
    private static final SecureRandom RNG = new SecureRandom();

    public interface ChangeListener {
        void onAnchorsChanged();
    }

    private static final class MobileLease {
        final String anchorId;
        final String ownerExt;
        final String leaseToken;
        final long generation;
        String ownerPlayer = "";
        String name;
        int dim;
        int x;
        int y;
        int z;
        int radius;
        long lastUpdateSeq;
        long expiresAtNanos;
        long updatedAtWallMs;

        MobileLease(String anchorId, String ownerExt, String leaseToken, long generation) {
            this.anchorId = anchorId;
            this.ownerExt = ownerExt;
            this.leaseToken = leaseToken;
            this.generation = generation;
        }
    }

    /**
     * Permanent strict multiplayer isolation check for any RTS anchor (fixed, virtual, or mobile).
     * <ul>
     *   <li>OP (non-GUEST): full read/write access (including unowned / default {@code fixed:v_spawn}).</li>
     *   <li>GUEST: strictly read-only on anchors owned by {@code guestOwner}; never write.</li>
     *   <li>Non-OP OWNER: read/write strictly on anchors where {@code ownerPlayer.equalsIgnoreCase(username)}.</li>
     *   <li>Unowned anchors ({@code ownerPlayer} blank) default strictly to OP-only.</li>
     * </ul>
     */
    public static boolean canAccessAnchor(RtsAnchorInfo anchor, String username, boolean isOp,
        String role, String guestOwner, boolean writeAccess) {
        if (anchor == null) {
            return false;
        }
        boolean isGuest = "GUEST".equalsIgnoreCase(role);
        if (isGuest) {
            if (writeAccess) {
                return false;
            }
            String owner = anchor.ownerPlayer != null ? anchor.ownerPlayer.trim() : "";
            String gOwner = guestOwner != null ? guestOwner.trim() : "";
            return !owner.isEmpty() && !gOwner.isEmpty() && owner.equalsIgnoreCase(gOwner);
        }
        if (isOp) {
            return true;
        }
        String owner = anchor.ownerPlayer != null ? anchor.ownerPlayer.trim() : "";
        String actor = username != null ? username.trim() : "";
        return !owner.isEmpty() && !actor.isEmpty() && owner.equalsIgnoreCase(actor);
    }

    public static String resolveRole(GridDeckContext ctx, String sessionId, boolean isOp) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null) {
            if (sq.isGuest(sessionId)) {
                return "GUEST";
            }
            String role = sq.getRole(sessionId);
            if (role != null && !role.trim().isEmpty()) {
                return role.trim();
            }
        }
        return isOp ? "OP" : "OWNER";
    }

    public static String resolveGuestOwner(GridDeckContext ctx, String sessionId) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null) {
            String go = sq.getGuestOwner(sessionId);
            if (go != null) {
                return go.trim();
            }
        }
        return "";
    }

    private final RtsWorldBridge worldBridge;
    private final RtsSettingsStore settingsStore;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, MobileLease> mobileLeases = new ConcurrentHashMap<String, MobileLease>();
    private final AtomicLong generationSeq = new AtomicLong(0L);
    private volatile ChangeListener changeListener;

    public RtsAnchorRegistry(RtsWorldBridge worldBridge, RtsSettingsStore settingsStore) {
        this(worldBridge, settingsStore, System::nanoTime);
    }

    public RtsAnchorRegistry(RtsWorldBridge worldBridge, RtsSettingsStore settingsStore, LongSupplier nanoClock) {
        this.worldBridge = worldBridge;
        this.settingsStore = settingsStore;
        this.nanoClock = nanoClock != null ? nanoClock : System::nanoTime;
    }

    public void setChangeListener(ChangeListener listener) {
        this.changeListener = listener;
    }

    /**
     * Reaps expired mobile anchor leases using monotonic nanoseconds.
     * Invoked periodically (even at 0 subscribers) and lazily before reads/updates.
     */
    public synchronized int reapExpired() {
        long now = nanoClock.getAsLong();
        int removed = 0;
        Iterator<Map.Entry<String, MobileLease>> it = mobileLeases.entrySet().iterator();
        while (it.hasNext()) {
            MobileLease lease = it.next().getValue();
            if (now >= lease.expiresAtNanos) {
                it.remove();
                removed++;
            }
        }
        if (removed > 0) {
            notifyChanged();
        }
        return removed;
    }

    public List<RtsAnchorInfo> listAllAnchors() {
        reapExpired();
        int maxR = settingsStore.snapshot().maxRadius;
        List<RtsAnchorInfo> out = new ArrayList<RtsAnchorInfo>();
        if (worldBridge != null) {
            out.addAll(worldBridge.listFixedNodes(maxR));
        }
        synchronized (this) {
            long now = nanoClock.getAsLong();
            for (MobileLease m : mobileLeases.values()) {
                if (now >= m.expiresAtNanos) continue;
                out.add(toAnchorInfo(m, maxR));
            }
        }
        return out;
    }

    public RtsAnchorInfo findAnchor(String anchorId) {
        if (anchorId == null || anchorId.isEmpty()) return null;
        reapExpired();
        int maxR = settingsStore.snapshot().maxRadius;
        if (anchorId.startsWith(MOBILE_PREFIX)) {
            synchronized (this) {
                MobileLease m = mobileLeases.get(anchorId);
                if (m == null || nanoClock.getAsLong() >= m.expiresAtNanos) {
                    return null;
                }
                return toAnchorInfo(m, maxR);
            }
        }
        if (worldBridge != null) {
            for (RtsAnchorInfo a : worldBridge.listFixedNodes(maxR)) {
                if (anchorId.equals(a.anchorId)) {
                    return a;
                }
            }
        }
        return null;
    }

    /**
     * Public entry point for {@code rts.anchor.v1} contract invoked via {@code provideWithContext}.
     */
    public synchronized ContractResult handleContract(ContractCallContext callCtx, Object payloadObj) {
        String callerExtId = callCtx != null ? callCtx.callerExtId() : null;
        if (callerExtId == null || callerExtId.trim().isEmpty()) {
            return ContractResult.error("unauthorized", "缺少宿主可信 callerExtId");
        }
        if (!(payloadObj instanceof Map)) {
            return ContractResult.error("bad_request", "请求负载必须为对象 Map");
        }
        Map<?, ?> p = (Map<?, ?>) payloadObj;
        String action = str(p, "action");
        if (action == null || action.isEmpty()) {
            return ContractResult.error("bad_request", "缺少 action 字段");
        }

        reapExpired();

        if ("register".equals(action)) {
            return handleRegister(callerExtId, p);
        }
        if ("update".equals(action)) {
            return handleUpdate(callerExtId, p);
        }
        if ("unregister".equals(action)) {
            return handleUnregister(callerExtId, p);
        }
        if ("contains".equals(action)) {
            return handleContains(p);
        }
        if ("list".equals(action)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("anchors", listAllAnchors());
            return ContractResult.ok(out);
        }
        return ContractResult.error("bad_request", "未知 action: " + action);
    }

    private ContractResult handleRegister(String callerExtId, Map<?, ?> p) {
        String rawId = str(p, "id");
        if (rawId == null || !SAFE_ID.matcher(rawId).matches()) {
            return ContractResult.error("bad_request", "移动锚点 id 非法（仅允许 1~48 位字母/数字/_/-）");
        }
        String anchorId = MOBILE_PREFIX + callerExtId + ":" + rawId;

        Double reqRadius = finiteDouble(p, "radius");
        if (reqRadius == null || reqRadius.doubleValue() <= 0.0D) {
            return ContractResult.error("bad_request", "radius 必须为正有限数");
        }
        Integer dim = intObj(p, "dim");
        Integer x = intObj(p, "x");
        Integer y = intObj(p, "y");
        Integer z = intObj(p, "z");
        if (dim == null || x == null || y == null || z == null) {
            return ContractResult.error("bad_request", "缺少必需坐标字段 dim/x/y/z");
        }
        if (y.intValue() < RtsGeometry.MIN_Y || y.intValue() > RtsGeometry.MAX_Y) {
            return ContractResult.error("bad_request", "y 必须在 0..255 范围内");
        }
        if (!RtsGeometry.isValidWorldCoord(x.intValue(), z.intValue())) {
            return ContractResult.error("bad_request", "x/z 超出 Minecraft 世界边界 (±" + RtsGeometry.MAX_WORLD_COORD + ")");
        }

        // Enforce quotas when creating a new anchor slot
        boolean replacing = mobileLeases.containsKey(anchorId);
        if (!replacing) {
            if (mobileLeases.size() >= MAX_MOBILE_GLOBAL) {
                return ContractResult.error("quota_exceeded", "全局移动锚点数量已达上限 (" + MAX_MOBILE_GLOBAL + ")");
            }
            int extCount = 0;
            for (MobileLease existing : mobileLeases.values()) {
                if (callerExtId.equals(existing.ownerExt)) extCount++;
            }
            if (extCount >= MAX_MOBILE_PER_EXT) {
                return ContractResult.error("quota_exceeded", "扩展 " + callerExtId + " 移动锚点数量已达上限 (" + MAX_MOBILE_PER_EXT + ")");
            }
        }

        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        int capRadius = Math.max(1, Math.min(cfg.maxMobileRadius, cfg.maxRadius));
        int effectiveRadius = Math.max(1, Math.min((int) Math.floor(reqRadius.doubleValue()), capRadius));

        long ttlMs = clampTtl(longObj(p, "ttlMs"));
        long nowNanos = nanoClock.getAsLong();

        String token = generateLeaseToken();
        long gen = generationSeq.incrementAndGet();
        MobileLease lease = new MobileLease(anchorId, callerExtId, token, gen);
        String ownerPlayer = str(p, "ownerPlayer");
        if (ownerPlayer == null || ownerPlayer.isEmpty()) {
            ownerPlayer = str(p, "owner");
        }
        lease.ownerPlayer = ownerPlayer != null ? ownerPlayer : "";
        String name = str(p, "name");
        lease.name = (name != null && !name.isEmpty()) ? truncate(name, 48) : (callerExtId + ":" + rawId);
        lease.dim = dim.intValue();
        lease.x = x.intValue();
        lease.y = y.intValue();
        lease.z = z.intValue();
        lease.radius = effectiveRadius;
        lease.lastUpdateSeq = 0L;
        lease.expiresAtNanos = nowNanos + ttlMs * 1_000_000L;
        lease.updatedAtWallMs = System.currentTimeMillis();

        mobileLeases.put(anchorId, lease);
        notifyChanged();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("anchorId", anchorId);
        out.put("ownerExt", callerExtId);
        out.put("leaseToken", token);
        out.put("generation", Long.valueOf(gen));
        out.put("effectiveRadius", Integer.valueOf(effectiveRadius));
        out.put("expiresInMs", Long.valueOf(ttlMs));
        return ContractResult.ok(out);
    }

    private ContractResult handleUpdate(String callerExtId, Map<?, ?> p) {
        String anchorId = str(p, "anchorId");
        String token = str(p, "leaseToken");
        Long gen = longObj(p, "generation");
        Long updateSeq = longObj(p, "updateSeq");
        if (anchorId == null || token == null || gen == null || updateSeq == null) {
            return ContractResult.error("bad_request", "update 必须提供 anchorId, leaseToken, generation, updateSeq");
        }
        if (anchorId.startsWith(FIXED_PREFIX)) {
            return ContractResult.error("forbidden", "禁止通过移动锚点契约修改固定 RTS 节点");
        }

        MobileLease lease = mobileLeases.get(anchorId);
        if (lease == null || nanoClock.getAsLong() >= lease.expiresAtNanos) {
            if (lease != null) {
                mobileLeases.remove(anchorId);
                notifyChanged();
            }
            return ContractResult.error("not_found", "移动锚点不存在或租约已过期（不可复活）");
        }
        if (!callerExtId.equals(lease.ownerExt)) {
            return ContractResult.error("unauthorized", "调用方扩展身份与锚点所有者不匹配");
        }
        if (!constantTimeEquals(token, lease.leaseToken)) {
            return ContractResult.error("unauthorized", "leaseToken 校验失败");
        }
        if (gen.longValue() != lease.generation) {
            return ContractResult.error("stale_generation", "generation 不匹配，可能已被新租约替换");
        }
        if (updateSeq.longValue() <= lease.lastUpdateSeq) {
            return ContractResult.error("stale_sequence", "updateSeq 必须严格递增");
        }

        Integer dim = intObj(p, "dim");
        Integer x = intObj(p, "x");
        Integer y = intObj(p, "y");
        Integer z = intObj(p, "z");
        if (y != null && (y.intValue() < RtsGeometry.MIN_Y || y.intValue() > RtsGeometry.MAX_Y)) {
            return ContractResult.error("bad_request", "y 必须在 0..255 范围内");
        }
        int nextX = x != null ? x.intValue() : lease.x;
        int nextZ = z != null ? z.intValue() : lease.z;
        if (!RtsGeometry.isValidWorldCoord(nextX, nextZ)) {
            return ContractResult.error("bad_request", "x/z 超出 Minecraft 世界边界 (±" + RtsGeometry.MAX_WORLD_COORD + ")");
        }

        if (p.containsKey("radius")) {
            Double reqRadius = finiteDouble(p, "radius");
            if (reqRadius == null || reqRadius.doubleValue() <= 0.0D) {
                return ContractResult.error("bad_request", "radius 必须为正有限数");
            }
            RtsSettingsStore.Data cfg = settingsStore.snapshot();
            int capRadius = Math.max(1, Math.min(cfg.maxMobileRadius, cfg.maxRadius));
            lease.radius = Math.max(1, Math.min((int) Math.floor(reqRadius.doubleValue()), capRadius));
        }
        if (dim != null) lease.dim = dim.intValue();
        if (x != null) lease.x = x.intValue();
        if (y != null) lease.y = y.intValue();
        if (z != null) lease.z = z.intValue();
        String name = str(p, "name");
        if (name != null && !name.isEmpty()) {
            lease.name = truncate(name, 48);
        }
        String ownerPlayer = str(p, "ownerPlayer");
        if (ownerPlayer == null || ownerPlayer.isEmpty()) {
            ownerPlayer = str(p, "owner");
        }
        if (ownerPlayer != null && !ownerPlayer.isEmpty()) {
            lease.ownerPlayer = ownerPlayer;
        }

        long ttlMs = clampTtl(longObj(p, "ttlMs"));
        lease.lastUpdateSeq = updateSeq.longValue();
        lease.expiresAtNanos = nanoClock.getAsLong() + ttlMs * 1_000_000L;
        lease.updatedAtWallMs = System.currentTimeMillis();
        notifyChanged();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("anchorId", lease.anchorId);
        out.put("generation", Long.valueOf(lease.generation));
        out.put("updateSeq", Long.valueOf(lease.lastUpdateSeq));
        out.put("effectiveRadius", Integer.valueOf(lease.radius));
        out.put("expiresInMs", Long.valueOf(ttlMs));
        return ContractResult.ok(out);
    }

    private ContractResult handleUnregister(String callerExtId, Map<?, ?> p) {
        String anchorId = str(p, "anchorId");
        String token = str(p, "leaseToken");
        Long gen = longObj(p, "generation");
        if (anchorId == null || token == null || gen == null) {
            return ContractResult.error("bad_request", "unregister 必须提供 anchorId, leaseToken, generation");
        }
        MobileLease lease = mobileLeases.get(anchorId);
        if (lease == null) {
            return ContractResult.error("not_found", "移动锚点不存在或已注销");
        }
        if (!callerExtId.equals(lease.ownerExt)) {
            return ContractResult.error("unauthorized", "调用方扩展身份与锚点所有者不匹配");
        }
        if (!constantTimeEquals(token, lease.leaseToken) || gen.longValue() != lease.generation) {
            return ContractResult.error("unauthorized", "leaseToken 或 generation 校验失败");
        }
        mobileLeases.remove(anchorId);
        notifyChanged();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("anchorId", anchorId);
        out.put("unregistered", Boolean.TRUE);
        return ContractResult.ok(out);
    }

    private ContractResult handleContains(Map<?, ?> p) {
        Integer dim = intObj(p, "dim");
        Double xObj = finiteDouble(p, "x");
        Double yObj = finiteDouble(p, "y");
        Double zObj = finiteDouble(p, "z");
        if (dim == null || xObj == null || yObj == null || zObj == null) {
            return ContractResult.error("bad_request", "contains 必须提供有限坐标 dim/x/y/z");
        }
        int bx = RtsGeometry.floorBlock(xObj.doubleValue());
        int by = RtsGeometry.floorBlock(yObj.doubleValue());
        int bz = RtsGeometry.floorBlock(zObj.doubleValue());
        String targetId = str(p, "anchorId");

        if (targetId != null && !targetId.isEmpty()) {
            RtsAnchorInfo anchor = findAnchor(targetId);
            if (anchor == null) {
                return ContractResult.error("not_found", "未找到指定锚点: " + targetId);
            }
            boolean inside = RtsGeometry.isBlockInsideCylinder(
                anchor.dim, anchor.x, anchor.z, anchor.radius, dim.intValue(), bx, by, bz);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("inside", Boolean.valueOf(inside));
            if (inside) out.put("matchedAnchorId", anchor.anchorId);
            return ContractResult.ok(out);
        }

        for (RtsAnchorInfo anchor : listAllAnchors()) {
            if (RtsGeometry.isBlockInsideCylinder(
                anchor.dim, anchor.x, anchor.z, anchor.radius, dim.intValue(), bx, by, bz)) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("inside", Boolean.TRUE);
                out.put("matchedAnchorId", anchor.anchorId);
                return ContractResult.ok(out);
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("inside", Boolean.FALSE);
        return ContractResult.ok(out);
    }

    public synchronized void clearMobileLeases() {
        mobileLeases.clear();
    }

    public synchronized int activeMobileCount() {
        reapExpired();
        return mobileLeases.size();
    }

    private void notifyChanged() {
        ChangeListener l = changeListener;
        if (l != null) {
            l.onAnchorsChanged();
        }
    }

    private static RtsAnchorInfo toAnchorInfo(MobileLease m, int maxRadius) {
        RtsAnchorInfo a = new RtsAnchorInfo();
        a.anchorId = m.anchorId;
        a.kind = "mobile";
        a.ownerExt = m.ownerExt;
        a.ownerPlayer = m.ownerPlayer != null ? m.ownerPlayer : "";
        a.name = m.name;
        a.tier = 0;
        a.radius = Math.min(m.radius, maxRadius);
        a.dim = m.dim;
        a.x = m.x;
        a.y = m.y;
        a.z = m.z;
        a.hasChunkLoader = false;
        a.loaded = true;
        a.active = true;
        a.forcedChunks = 0;
        a.generation = m.generation;
        a.updatedAt = m.updatedAtWallMs;
        return a;
    }

    private static long clampTtl(Long req) {
        if (req == null) return DEFAULT_TTL_MS;
        return Math.max(MIN_TTL_MS, Math.min(MAX_TTL_MS, req.longValue()));
    }

    private static String generateLeaseToken() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte v : b) {
            int iv = v & 0xFF;
            if (iv < 16) sb.append('0');
            sb.append(Integer.toHexString(iv));
        }
        return sb.toString();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static String str(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static Integer intObj(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return Integer.valueOf(((Number) v).intValue());
        }
        return null;
    }

    private static Long longObj(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return Long.valueOf(((Number) v).longValue());
        }
        return null;
    }

    private static Double finiteDouble(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return Double.valueOf(d);
        }
        return null;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
