package com.general000.griddeck.ext.tst.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.tst.model.DysonGalaxyEntry;
import com.general000.griddeck.ext.tst.model.TstBridgeSnapshot;
import com.general000.griddeck.ext.tst.model.TstGalaxyCatalog;
import com.general000.griddeck.ext.tst.model.WirelessComputationEntry;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Pure-reflection bridge for Twist Space Technology ({@code TwistSpaceTechnology-0.8.3.jar}).
 * <p>
 * Targets active in-memory {@code WorldSavedData} maps only (zero chunk loading, zero compile-time
 * {@code com.Nxer.*} imports, Java 8 compatible):
 * <ul>
 *   <li>{@code com.Nxer.TwistSpaceTechnology.system.DysonSphereProgram.logic.DSP_DataStorageMaps}</li>
 *   <li>{@code com.Nxer.TwistSpaceTechnology.system.WirelessDataNetWork.WirelessDataPacket}</li>
 * </ul>
 */
public final class TstReflectBridge implements TstBridge {

    public static final String TST_MOD_ID = "TwistSpaceTechnology";
    public static final String CLS_DSP_MAPS =
        "com.Nxer.TwistSpaceTechnology.system.DysonSphereProgram.logic.DSP_DataStorageMaps";
    public static final String CLS_DSP_CELL =
        "com.Nxer.TwistSpaceTechnology.system.DysonSphereProgram.logic.DSP_DataCell";
    public static final String CLS_WIRELESS_PACKET =
        "com.Nxer.TwistSpaceTechnology.system.WirelessDataNetWork.WirelessDataPacket";

    private final Logger log;
    private final String detectedVersion;

    // Dyson Sphere Program handles
    private final boolean dysonAvailable;
    private final Field fDysonSpheres;
    private final Field fDspTeamName;
    private final Field fUuidName;
    private volatile CellAccessor cachedCellAccessor;

    // Wireless Computation Network handles
    private final boolean computationAvailable;
    private final Field fTeamWirelessData;
    private volatile PacketAccessor cachedPacketAccessor;

    public TstReflectBridge(Logger log) {
        this.log = log;
        this.detectedVersion = detectTstModVersion();

        Class<?> clsDspMaps = loadClass(CLS_DSP_MAPS);
        this.fDysonSpheres = findField(clsDspMaps, "DysonSpheres");
        this.fDspTeamName = findField(clsDspMaps, "DSP_TeamName");
        this.fUuidName = findField(clsDspMaps, "UUID_Name");
        this.dysonAvailable = (this.fDysonSpheres != null);

        Class<?> clsCell = loadClass(CLS_DSP_CELL);
        if (clsCell != null) {
            this.cachedCellAccessor = new CellAccessor(clsCell);
        }

        Class<?> clsWireless = loadClass(CLS_WIRELESS_PACKET);
        this.fTeamWirelessData = findField(clsWireless, "TeamWirelessData");
        this.computationAvailable = (this.fTeamWirelessData != null);
        if (clsWireless != null) {
            this.cachedPacketAccessor = new PacketAccessor(clsWireless);
        }

        if (this.log != null) {
            this.log.info(
                "[ext.tst] TST reflection probe: version={}, dyson={}, computation={}, teamMap={}, uuidMap={}",
                this.detectedVersion,
                Boolean.valueOf(this.dysonAvailable),
                Boolean.valueOf(this.computationAvailable),
                Boolean.valueOf(this.fDspTeamName != null),
                Boolean.valueOf(this.fUuidName != null));
        }
    }

    @Override
    public boolean isDysonAvailable() {
        return dysonAvailable;
    }

    @Override
    public boolean isComputationAvailable() {
        return computationAvailable;
    }

    @Override
    public String getHealthStatus() {
        if (dysonAvailable && computationAvailable) {
            return "ACTIVE";
        }
        if (dysonAvailable || computationAvailable) {
            return "FALLBACK";
        }
        return "FAILED";
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        if (dysonAvailable && computationAvailable) {
            return "TST DSP_DataStorageMaps & WirelessDataPacket resolved (version=" + detectedVersion + ")";
        }
        if (dysonAvailable) {
            return "Partial TST reflection: DSP_DataStorageMaps resolved, WirelessDataPacket unavailable";
        }
        if (computationAvailable) {
            return "Partial TST reflection: WirelessDataPacket resolved, DSP_DataStorageMaps unavailable";
        }
        return "TwistSpaceTechnology classes not detected; running degraded empty fallback";
    }

    @Override
    public TstBridgeSnapshot readSnapshot() {
        TstBridgeSnapshot snap = new TstBridgeSnapshot();
        snap.dysonAvailable = this.dysonAvailable;
        snap.computationAvailable = this.computationAvailable;

        // 1. Read optional DSP_TeamName & UUID_Name lookup tables first (shared by Dyson + Computation)
        Map<String, String> teamNameMap = readStringMap(this.fDspTeamName);
        Map<String, String> uuidNameMap = readStringMap(this.fUuidName);
        snap.teamNames.putAll(teamNameMap);
        snap.ownerNames.putAll(uuidNameMap);

        // 2. Read Dyson Sphere 7-galaxy in-memory WorldSavedData map
        if (this.dysonAvailable && this.fDysonSpheres != null) {
            readDysonSpheres(snap, teamNameMap, uuidNameMap);
        }

        // 3. Read Wireless Computation Network in-memory map
        if (this.computationAvailable && this.fTeamWirelessData != null) {
            readWirelessComputation(snap, teamNameMap, uuidNameMap);
        }

        return snap;
    }

    private void readDysonSpheres(TstBridgeSnapshot snap, Map<String, String> teamNameMap,
        Map<String, String> uuidNameMap) {
        Object rawOuter;
        try {
            rawOuter = this.fDysonSpheres.get(null);
        } catch (Throwable t) {
            logDebug("Failed reading DSP_DataStorageMaps.DysonSpheres: " + t.getMessage());
            return;
        }
        if (!(rawOuter instanceof Map)) {
            return;
        }
        Map<?, ?> outer = (Map<?, ?>) rawOuter;
        for (Map.Entry<?, ?> teamEntry : outer.entrySet()) {
            if (teamEntry == null || teamEntry.getKey() == null) {
                continue;
            }
            String teamId = String.valueOf(teamEntry.getKey()).trim();
            if (teamId.isEmpty()) {
                continue;
            }
            if (!snap.knownDysonTeams.contains(teamId)) {
                snap.knownDysonTeams.add(teamId);
            }

            Object rawInner = teamEntry.getValue();
            if (!(rawInner instanceof Map)) {
                continue;
            }
            Map<?, ?> galaxyMap = (Map<?, ?>) rawInner;
            for (Map.Entry<?, ?> galEntry : galaxyMap.entrySet()) {
                if (galEntry == null || galEntry.getValue() == null) {
                    continue;
                }
                try {
                    String galaxyRaw = extractGalaxyName(galEntry.getKey());
                    Object cellObj = galEntry.getValue();
                    CellAccessor acc = resolveCellAccessor(cellObj.getClass());
                    DysonGalaxyEntry entry = readDysonCellReflectively(
                        acc, teamId, galaxyRaw, cellObj, teamNameMap, uuidNameMap);
                    if (entry != null) {
                        snap.dysonGalaxies.add(entry);
                        if (notBlank(entry.ownerName) && !snap.ownerNames.containsKey(teamId)) {
                            snap.ownerNames.put(teamId, entry.ownerName);
                        }
                        if (notBlank(entry.teamName) && !snap.teamNames.containsKey(teamId)) {
                            snap.teamNames.put(teamId, entry.teamName);
                        }
                    }
                } catch (Throwable t) {
                    logDebug("Failed reading DSP_DataCell for team " + teamId + ": " + t.getMessage());
                }
            }
        }
    }

    private void readWirelessComputation(TstBridgeSnapshot snap, Map<String, String> teamNameMap,
        Map<String, String> uuidNameMap) {
        Object rawMap;
        try {
            rawMap = this.fTeamWirelessData.get(null);
        } catch (Throwable t) {
            logDebug("Failed reading WirelessDataPacket.TeamWirelessData: " + t.getMessage());
            return;
        }
        if (!(rawMap instanceof Map)) {
            return;
        }
        Map<?, ?> map = (Map<?, ?>) rawMap;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (e == null || e.getKey() == null || e.getValue() == null) {
                continue;
            }
            String teamId = String.valueOf(e.getKey()).trim();
            if (teamId.isEmpty()) {
                continue;
            }
            try {
                Object packetObj = e.getValue();
                PacketAccessor acc = resolvePacketAccessor(packetObj.getClass());
                WirelessComputationEntry entry = readWirelessPacketReflectively(
                    acc, teamId, packetObj, teamNameMap, uuidNameMap);
                if (entry != null) {
                    snap.computationNetworks.add(entry);
                }
            } catch (Throwable t) {
                logDebug("Failed reading WirelessDataPacket for team " + teamId + ": " + t.getMessage());
            }
        }
    }

    private CellAccessor resolveCellAccessor(Class<?> cls) {
        CellAccessor cur = this.cachedCellAccessor;
        if (cur != null && cur.targetClass == cls) {
            return cur;
        }
        CellAccessor created = new CellAccessor(cls);
        this.cachedCellAccessor = created;
        return created;
    }

    private PacketAccessor resolvePacketAccessor(Class<?> cls) {
        PacketAccessor cur = this.cachedPacketAccessor;
        if (cur != null && cur.targetClass == cls) {
            return cur;
        }
        PacketAccessor created = new PacketAccessor(cls);
        this.cachedPacketAccessor = created;
        return created;
    }

    // ---- Reflective Extraction Helpers ----

    public static DysonGalaxyEntry readDysonCellReflectively(Object cellObj, String teamId, String galaxyKeyName,
        Map<String, String> teamNameMap, Map<String, String> uuidNameMap) {
        if (cellObj == null) {
            return null;
        }
        return readDysonCellReflectively(
            new CellAccessor(cellObj.getClass()), teamId, galaxyKeyName, cellObj, teamNameMap, uuidNameMap);
    }

    private static DysonGalaxyEntry readDysonCellReflectively(CellAccessor acc, String teamId, String galaxyKeyName,
        Object cellObj, Map<String, String> teamNameMap, Map<String, String> uuidNameMap) {
        String cellGalaxy = extractGalaxyName(readMember(cellObj, acc.fGalaxy, acc.mGetGalaxy));
        String resolvedGalaxyKey = notBlank(galaxyKeyName) ? galaxyKeyName : cellGalaxy;
        TstGalaxyCatalog.GalaxyMeta meta = TstGalaxyCatalog.resolve(resolvedGalaxyKey);

        String cellOwner = asCleanString(readMember(cellObj, acc.fOwnerName, acc.mGetOwnerName));
        String ownerName = firstNonBlank(
            cellOwner,
            uuidNameMap != null ? uuidNameMap.get(teamId) : null,
            teamId);
        String teamName = firstNonBlank(
            teamNameMap != null ? teamNameMap.get(teamId) : null,
            uuidNameMap != null ? uuidNameMap.get(teamId) : null,
            cellOwner,
            teamId);

        long sails = Math.max(0L, extractMetricLong(readMember(cellObj, acc.fSolarSail, acc.mGetSolarSail)));
        long nodes = Math.max(0L, extractMetricLong(readMember(cellObj, acc.fNode, acc.mGetNode)));

        boolean useBig = extractBoolean(readMember(cellObj, acc.fUseBigInt, acc.mShouldUseBigInteger), false);

        BigInteger longMax = extractBigInteger(readMember(cellObj, acc.fMaxPower, acc.mGetMaxPower));
        BigInteger longUsed = extractBigInteger(readMember(cellObj, acc.fUsedPower, acc.mGetUsedPower));
        Object rawCanUse = readMember(cellObj, acc.fCanUsePower, acc.mGetPowerCanUse);
        BigInteger longAvail = rawCanUse != null
            ? extractBigInteger(rawCanUse)
            : longMax.subtract(longUsed).max(BigInteger.ZERO);

        BigInteger bigMax = extractBigInteger(readMember(cellObj, acc.fBigMaxPower, acc.mGetBigMaxPower));
        BigInteger bigUsed = extractBigInteger(readMember(cellObj, acc.fBigUsedPower, acc.mGetBigUsedPower));
        Object rawBigCanUse = readMember(cellObj, acc.fBigCanUsePower, acc.mGetBigCanUsePower);
        BigInteger bigAvail = rawBigCanUse != null
            ? extractBigInteger(rawBigCanUse)
            : bigMax.subtract(bigUsed).max(BigInteger.ZERO);

        BigInteger finalMax;
        BigInteger finalUsed;
        BigInteger finalAvail;
        if (useBig || (bigMax.signum() > 0 && bigMax.compareTo(longMax) > 0)) {
            useBig = true;
            finalMax = bigMax.signum() > 0 ? bigMax : longMax;
            finalUsed = (bigUsed.signum() > 0 || bigMax.signum() > 0) ? bigUsed : longUsed;
            if (rawBigCanUse != null) {
                finalAvail = bigAvail;
            } else if (rawCanUse instanceof BigInteger) {
                finalAvail = (BigInteger) rawCanUse;
            } else {
                finalAvail = finalMax.subtract(finalUsed).max(BigInteger.ZERO);
            }
        } else {
            finalMax = longMax;
            finalUsed = longUsed;
            finalAvail = longAvail;
        }

        Object rawDelete = readMember(cellObj, acc.fSolarSailToDelete, acc.mGetSolarSailToDelete);
        long solarSailToDelete = rawDelete != null
            ? Math.max(0L, extractMetricLong(rawDelete))
            : TstGalaxyCatalog.computeFallbackSailToDelete(sails, nodes);

        DysonGalaxyEntry entry = new DysonGalaxyEntry();
        entry.teamId = teamId;
        entry.teamName = teamName;
        entry.ownerName = ownerName;
        entry.galaxy = meta.id;
        entry.galaxyZh = meta.nameZh;
        entry.galaxyEn = meta.nameEn;
        entry.galaxyOrder = meta.order;
        entry.present = true;
        entry.solarSails = sails;
        entry.nodes = nodes;
        entry.solarSailToDelete = solarSailToDelete;
        entry.usingBigInteger = useBig;
        entry.maxPowerPoint = finalMax.max(BigInteger.ZERO).toString();
        entry.usedPowerPoint = finalUsed.max(BigInteger.ZERO).toString();
        entry.availablePowerPoint = finalAvail.max(BigInteger.ZERO).toString();
        entry.refreshDerived();
        return entry;
    }

    public static WirelessComputationEntry readWirelessPacketReflectively(Object packetObj, String teamId,
        Map<String, String> teamNameMap, Map<String, String> uuidNameMap) {
        if (packetObj == null) {
            return null;
        }
        return readWirelessPacketReflectively(
            new PacketAccessor(packetObj.getClass()), teamId, packetObj, teamNameMap, uuidNameMap);
    }

    private static WirelessComputationEntry readWirelessPacketReflectively(PacketAccessor acc, String teamId,
        Object packetObj, Map<String, String> teamNameMap, Map<String, String> uuidNameMap) {
        String pktTeam = asCleanString(readMember(packetObj, acc.fTeamName, acc.mGetTeamName));
        String teamName = firstNonBlank(
            teamNameMap != null ? teamNameMap.get(teamId) : null,
            uuidNameMap != null ? uuidNameMap.get(teamId) : null,
            pktTeam,
            teamId);

        boolean wirelessEnabled = extractBoolean(
            readMember(packetObj, acc.fWirelessEnabled, acc.mIsWirelessEnabled), false);

        Object rawAstral = readMember(packetObj, acc.fAstralArray, acc.mGetAstralArray);
        boolean astralActive = false;
        long astralValue = 0L;
        if (rawAstral instanceof Boolean) {
            astralActive = ((Boolean) rawAstral).booleanValue();
            astralValue = astralActive ? 1L : 0L;
        } else if (rawAstral != null) {
            astralValue = Math.max(0L, extractMetricLong(rawAstral));
            astralActive = astralValue > 0L;
        }

        long latestUpload = Math.max(0L, extractMetricLong(
            readMember(packetObj, acc.fLatestUpload, acc.mGetLatestUpload)));
        long previewUploaded = Math.max(0L, extractMetricLong(
            readMember(packetObj, acc.fPreviewUploaded, acc.mGetPreviewUploaded)));
        long latestDownload = Math.max(0L, extractMetricLong(
            readMember(packetObj, acc.fLatestDownload, acc.mGetLatestDownload)));
        long previewDownloaded = Math.max(0L, extractMetricLong(
            readMember(packetObj, acc.fPreviewDownloaded, acc.mGetPreviewDownloaded)));

        Object posObj = readMember(packetObj, acc.fControllerPos, acc.mGetControllerPos);
        int[] xyz = extractVec3(posObj);
        Object rawDim = readMember(packetObj, acc.fControllerDim, acc.mGetControllerDim);
        int dim = rawDim instanceof Number ? ((Number) rawDim).intValue() : 0;

        WirelessComputationEntry entry = new WirelessComputationEntry();
        entry.teamId = teamId;
        entry.teamName = teamName;
        entry.wirelessEnabled = wirelessEnabled;
        entry.astralArrayActive = astralActive;
        entry.latestActivatedAstralArray = astralValue;
        entry.latestUpload = latestUpload;
        entry.previewUploaded = previewUploaded;
        entry.latestDownload = latestDownload;
        entry.previewDownloaded = previewDownloaded;
        if (xyz != null) {
            entry.hasPosition = true;
            entry.dim = dim;
            entry.x = xyz[0];
            entry.y = xyz[1];
            entry.z = xyz[2];
        }
        entry.refreshDerived();
        return entry;
    }

    /**
     * Extracts an {@code [x, y, z]} integer triple from StructureLib {@code Vec3Impl} or similar coordinate objects.
     */
    public static int[] extractVec3(Object vec) {
        if (vec == null) {
            return null;
        }
        Class<?> cls = vec.getClass();
        // 1. StructureLib Vec3Impl standard getters: get0(), get1(), get2()
        Integer x0 = invokeIntMethod(vec, cls, "get0");
        Integer y0 = invokeIntMethod(vec, cls, "get1");
        Integer z0 = invokeIntMethod(vec, cls, "get2");
        if (x0 != null && y0 != null && z0 != null) {
            return new int[] { x0.intValue(), y0.intValue(), z0.intValue() };
        }
        // 2. StructureLib Vec3Impl fields: val0, val1, val2
        Integer fx0 = readIntField(vec, cls, "val0");
        Integer fy0 = readIntField(vec, cls, "val1");
        Integer fz0 = readIntField(vec, cls, "val2");
        if (fx0 != null && fy0 != null && fz0 != null) {
            return new int[] { fx0.intValue(), fy0.intValue(), fz0.intValue() };
        }
        // 3. Common getters: getX(), getY(), getZ()
        Integer gx = invokeIntMethod(vec, cls, "getX");
        Integer gy = invokeIntMethod(vec, cls, "getY");
        Integer gz = invokeIntMethod(vec, cls, "getZ");
        if (gx != null && gy != null && gz != null) {
            return new int[] { gx.intValue(), gy.intValue(), gz.intValue() };
        }
        // 4. Common fields: x/y/z, posX/posY/posZ, xCoord/yCoord/zCoord
        String[][] triplets = new String[][] {
            new String[] { "x", "y", "z" },
            new String[] { "posX", "posY", "posZ" },
            new String[] { "xCoord", "yCoord", "zCoord" }
        };
        for (int i = 0; i < triplets.length; i++) {
            Integer tx = readIntField(vec, cls, triplets[i][0]);
            Integer ty = readIntField(vec, cls, triplets[i][1]);
            Integer tz = readIntField(vec, cls, triplets[i][2]);
            if (tx != null && ty != null && tz != null) {
                return new int[] { tx.intValue(), ty.intValue(), tz.intValue() };
            }
        }
        return null;
    }

    /**
     * Extracts a {@code long} metric from scalar numbers, {@code BigInteger}, arrays, {@code Collection},
     * {@code Map}, or wrapper types exposing {@code sum()}/{@code avgLong()}/{@code longValue()}/{@code get()}.
     */
    public static long extractMetricLong(Object val) {
        if (val == null) {
            return 0L;
        }
        if (val instanceof BigInteger) {
            return clampBigToLong((BigInteger) val);
        }
        if (val instanceof Number) {
            return ((Number) val).longValue();
        }
        if (val instanceof long[]) {
            long[] arr = (long[]) val;
            long sum = 0L;
            for (int i = 0; i < arr.length; i++) {
                sum = saturatingAdd(sum, arr[i]);
            }
            return sum;
        }
        if (val instanceof int[]) {
            int[] arr = (int[]) val;
            long sum = 0L;
            for (int i = 0; i < arr.length; i++) {
                sum = saturatingAdd(sum, arr[i]);
            }
            return sum;
        }
        if (val instanceof Collection) {
            long sum = 0L;
            for (Object item : (Collection<?>) val) {
                sum = saturatingAdd(sum, extractMetricLong(item));
            }
            return sum;
        }
        if (val instanceof Map) {
            long sum = 0L;
            for (Object v : ((Map<?, ?>) val).values()) {
                sum = saturatingAdd(sum, extractMetricLong(v));
            }
            return sum;
        }
        if (val instanceof CharSequence) {
            try {
                return Long.parseLong(val.toString().trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        Class<?> cls = val.getClass();
        String[] helperMethods = new String[] { "sum", "avgLong", "longValue", "get" };
        for (int i = 0; i < helperMethods.length; i++) {
            Method m = findMethod(cls, helperMethods[i]);
            if (m != null) {
                try {
                    Object r = m.invoke(val);
                    if (r != null && r != val) {
                        return extractMetricLong(r);
                    }
                } catch (Throwable ignored) {}
            }
        }
        return 0L;
    }

    static BigInteger extractBigInteger(Object val) {
        if (val == null) {
            return BigInteger.ZERO;
        }
        if (val instanceof BigInteger) {
            return (BigInteger) val;
        }
        if (val instanceof Number) {
            return BigInteger.valueOf(((Number) val).longValue());
        }
        if (val instanceof CharSequence) {
            return TstGalaxyCatalog.parseBigInt(val.toString());
        }
        return BigInteger.ZERO;
    }

    private static boolean extractBoolean(Object val, boolean def) {
        if (val instanceof Boolean) {
            return ((Boolean) val).booleanValue();
        }
        if (val instanceof Number) {
            return ((Number) val).longValue() != 0L;
        }
        return def;
    }

    private static String extractGalaxyName(Object key) {
        if (key == null) {
            return "";
        }
        if (key instanceof Enum) {
            return ((Enum<?>) key).name();
        }
        Method mName = findMethod(key.getClass(), "name");
        if (mName != null) {
            try {
                Object r = mName.invoke(key);
                if (r != null) {
                    return String.valueOf(r).trim();
                }
            } catch (Throwable ignored) {}
        }
        return String.valueOf(key).trim();
    }

    private Map<String, String> readStringMap(Field f) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (f == null) {
            return out;
        }
        try {
            Object raw = f.get(null);
            if (!(raw instanceof Map)) {
                return out;
            }
            Map<?, ?> m = (Map<?, ?>) raw;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e == null || e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                String k = String.valueOf(e.getKey()).trim();
                String v = String.valueOf(e.getValue()).trim();
                if (!k.isEmpty() && !v.isEmpty()) {
                    out.put(k, v);
                }
            }
        } catch (Throwable t) {
            logDebug("Failed reading string map field " + f.getName() + ": " + t.getMessage());
        }
        return out;
    }

    public static String detectTstModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get(TST_MOD_ID);
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            return Loader.isModLoaded(TST_MOD_ID) ? "unknown" : "not_loaded";
        } catch (Throwable ignored) {
            return "not_loaded";
        }
    }

    // ---- Reflection Accessor Caches ----

    private static final class CellAccessor {

        final Class<?> targetClass;
        final Field fOwnerName;
        final Method mGetOwnerName;
        final Field fGalaxy;
        final Method mGetGalaxy;
        final Field fSolarSail;
        final Method mGetSolarSail;
        final Field fNode;
        final Method mGetNode;
        final Field fMaxPower;
        final Method mGetMaxPower;
        final Field fUsedPower;
        final Method mGetUsedPower;
        final Field fCanUsePower;
        final Method mGetPowerCanUse;
        final Field fUseBigInt;
        final Method mShouldUseBigInteger;
        final Field fBigMaxPower;
        final Method mGetBigMaxPower;
        final Field fBigUsedPower;
        final Method mGetBigUsedPower;
        final Field fBigCanUsePower;
        final Method mGetBigCanUsePower;
        final Field fSolarSailToDelete;
        final Method mGetSolarSailToDelete;

        CellAccessor(Class<?> cls) {
            this.targetClass = cls;
            this.fOwnerName = findFirstField(cls, "ownerName", "mOwnerName");
            this.mGetOwnerName = findFirstMethod(cls, "getOwnerName");
            this.fGalaxy = findFirstField(cls, "galaxy", "dspGalaxy");
            this.mGetGalaxy = findFirstMethod(cls, "getGalaxy");
            this.fSolarSail = findFirstField(cls, "amountDSPSolarSail", "dspSolarSail");
            this.mGetSolarSail = findFirstMethod(cls, "getDSPSolarSail", "getAmountDSPSolarSail");
            this.fNode = findFirstField(cls, "amountDSPNode", "dspNode");
            this.mGetNode = findFirstMethod(cls, "getDSPNode", "getAmountDSPNode");
            this.fMaxPower = findFirstField(cls, "maxDSPPowerPoint");
            this.mGetMaxPower = findFirstMethod(cls, "getMaxDSPPowerPoint");
            this.fUsedPower = findFirstField(cls, "usedDSPPowerPoint");
            this.mGetUsedPower = findFirstMethod(cls, "getUsedDSPPowerPoint");
            this.fCanUsePower = findFirstField(cls, "dspPowerPointCanUse", "canUseDSPPowerPoint");
            this.mGetPowerCanUse = findFirstMethod(cls, "getDSPPowerPointCanUse");
            this.fUseBigInt = findFirstField(cls, "shouldUseBigInteger", "useBigInteger", "isUsingBigInteger");
            this.mShouldUseBigInteger = findFirstMethod(cls, "shouldUseBigInteger", "isUsingBigInteger");

            // BigInteger power fields: check explicit known names first, then auto-discover typed BigInteger fields
            Field bMax = findFirstField(
                cls,
                "maxDSPPowerPointBigInteger",
                "maxDSPPowerPointBigInt",
                "bigMaxDSPPowerPoint",
                "BigIntegerMaxDSPPowerPoint",
                "maxPowerPointBigInteger");
            Field bUsed = findFirstField(
                cls,
                "usedDSPPowerPointBigInteger",
                "usedDSPPowerPointBigInt",
                "bigUsedDSPPowerPoint",
                "BigIntegerUsedDSPPowerPoint",
                "usedPowerPointBigInteger");
            Field bCanUse = findFirstField(
                cls,
                "dspPowerPointCanUseBigInteger",
                "canUseDSPPowerPointBigInteger",
                "bigDSPPowerPointCanUse");
            if (bMax == null || bUsed == null || bCanUse == null) {
                Field[] discovered = discoverBigIntPowerFields(cls);
                if (bMax == null) {
                    bMax = discovered[0];
                }
                if (bUsed == null) {
                    bUsed = discovered[1];
                }
                if (bCanUse == null) {
                    bCanUse = discovered[2];
                }
            }
            this.fBigMaxPower = bMax;
            this.fBigUsedPower = bUsed;
            this.fBigCanUsePower = bCanUse;

            this.mGetBigMaxPower = findFirstMethod(
                cls,
                "getMaxDSPPowerPointBigInteger",
                "getDSPPowerPointBigInt",
                "getMaxPowerPointBigInteger");
            this.mGetBigUsedPower = findFirstMethod(
                cls,
                "getUsedDSPPowerPointBigInteger",
                "getUsedPowerPointBigInteger");
            this.mGetBigCanUsePower = findFirstMethod(
                cls,
                "getDSPPowerPointCanUseBigInteger",
                "getCanUseDSPPowerPointBigInteger",
                "getPowerPointCanUseBigInteger");

            this.fSolarSailToDelete = findFirstField(cls, "solarSailToDelete", "amountDSPSolarSailToDelete");
            this.mGetSolarSailToDelete = findFirstMethod(cls, "getSolarSailToDelete");
        }
    }

    private static final class PacketAccessor {

        final Class<?> targetClass;
        final Field fTeamName;
        final Method mGetTeamName;
        final Field fWirelessEnabled;
        final Method mIsWirelessEnabled;
        final Field fAstralArray;
        final Method mGetAstralArray;
        final Field fLatestUpload;
        final Method mGetLatestUpload;
        final Field fPreviewUploaded;
        final Method mGetPreviewUploaded;
        final Field fLatestDownload;
        final Method mGetLatestDownload;
        final Field fPreviewDownloaded;
        final Method mGetPreviewDownloaded;
        final Field fControllerPos;
        final Method mGetControllerPos;
        final Field fControllerDim;
        final Method mGetControllerDim;

        PacketAccessor(Class<?> cls) {
            this.targetClass = cls;
            this.fTeamName = findFirstField(cls, "teamName", "ownerName", "owner");
            this.mGetTeamName = findFirstMethod(cls, "getTeamName", "getOwnerName");
            this.fWirelessEnabled = findFirstField(cls, "wirelessEnabled", "isWirelessEnabled");
            this.mIsWirelessEnabled = findFirstMethod(cls, "isWirelessEnabled", "getWirelessEnabled");
            this.fAstralArray = findFirstField(cls, "latestActivatedAstralArray", "activatedAstralArray");
            this.mGetAstralArray = findFirstMethod(cls, "getLatestActivatedAstralArray");
            this.fLatestUpload = findFirstField(cls, "latestUpload");
            this.mGetLatestUpload = findFirstMethod(cls, "getLatestUpload");
            this.fPreviewUploaded = findFirstField(cls, "previewUploaded");
            this.mGetPreviewUploaded = findFirstMethod(cls, "getPreviewUploaded");
            this.fLatestDownload = findFirstField(cls, "latestDownload");
            this.mGetLatestDownload = findFirstMethod(cls, "getLatestDownload");
            this.fPreviewDownloaded = findFirstField(cls, "previewDownloaded");
            this.mGetPreviewDownloaded = findFirstMethod(cls, "getPreviewDownloaded");
            this.fControllerPos = findFirstField(cls, "controllerPosition", "controllerPos");
            this.mGetControllerPos = findFirstMethod(cls, "getControllerPosition");
            this.fControllerDim = findFirstField(
                cls, "controllerDim", "controllerDimension", "dimensionId", "dimension", "dimId", "dim", "worldId");
            this.mGetControllerDim = findFirstMethod(cls, "getControllerDim", "getDimensionId", "getDim");
        }
    }

    // ---- Low-level Reflection Utilities ----

    private static Field[] discoverBigIntPowerFields(Class<?> cls) {
        Field[] result = new Field[3]; // [0]=max, [1]=used, [2]=canUse
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (f.getType() != BigInteger.class) {
                    continue;
                }
                String lower = f.getName().toLowerCase(Locale.ROOT);
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {}
                if (result[0] == null && (lower.contains("max") || lower.contains("total"))) {
                    result[0] = f;
                } else if (result[1] == null && lower.contains("used")) {
                    result[1] = f;
                } else if (result[2] == null && (lower.contains("canuse") || lower.contains("avail") || lower.contains("free"))) {
                    result[2] = f;
                }
            }
            cur = cur.getSuperclass();
        }
        return result;
    }

    private static Object readMember(Object target, Field field, Method getter) {
        if (target == null) {
            return null;
        }
        if (getter != null) {
            try {
                Object val = getter.invoke(target);
                if (val != null) {
                    return val;
                }
            } catch (Throwable ignored) {}
        }
        if (field != null) {
            try {
                return field.get(target);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Integer invokeIntMethod(Object target, Class<?> cls, String name) {
        Method m = findMethod(cls, name);
        if (m == null) {
            return null;
        }
        try {
            Object v = m.invoke(target);
            if (v instanceof Number) {
                return Integer.valueOf(((Number) v).intValue());
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Integer readIntField(Object target, Class<?> cls, String name) {
        Field f = findField(cls, name);
        if (f == null) {
            return null;
        }
        try {
            Object v = f.get(target);
            if (v instanceof Number) {
                return Integer.valueOf(((Number) v).intValue());
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Class<?> loadClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findFirstField(Class<?> cls, String... names) {
        if (cls == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            Field f = findField(cls, names[i]);
            if (f != null) {
                return f;
            }
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null || name == null) {
            return null;
        }
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Method findFirstMethod(Class<?> cls, String... names) {
        if (cls == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            Method m = findMethod(cls, names[i]);
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null || name == null) {
            return null;
        }
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static long clampBigToLong(BigInteger bi) {
        if (bi == null) {
            return 0L;
        }
        if (bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            return Long.MAX_VALUE;
        }
        if (bi.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0) {
            return Long.MIN_VALUE;
        }
        return bi.longValue();
    }

    private static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    private static String asCleanString(Object o) {
        if (o == null) {
            return "";
        }
        return String.valueOf(o).trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String firstNonBlank(String... candidates) {
        for (int i = 0; i < candidates.length; i++) {
            if (notBlank(candidates[i])) {
                return candidates[i].trim();
            }
        }
        return "";
    }

    private void logDebug(String msg) {
        if (this.log != null) {
            this.log.debug("[ext.tst] {}", msg);
        }
    }
}
