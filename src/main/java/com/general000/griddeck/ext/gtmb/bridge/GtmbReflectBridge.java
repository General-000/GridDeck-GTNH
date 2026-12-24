package com.general000.griddeck.ext.gtmb.bridge;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.ExtCommandUtil;
import com.general000.griddeck.core.util.ExtReflectUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import cpw.mods.fml.common.Loader;

/**
 * 100% reflection-based bridge for GT-Miao-Blueprint ({@code gtmb-v0.3.62.jar}, modid {@code "gtmb"}).
 * <p>
 * Zero compile-time {@code com.miaokatze.*}, {@code appeng.*}, or {@code gregtech.*} imports.
 * Strictly read-only with respect to world structures (zero web-triggered world placement).
 */
public final class GtmbReflectBridge implements GtmbBridge {

    public static final int MAX_THUMBNAIL_BYTES = 256 * 1024;
    public static final int MAX_PREVIEW_VOXELS = 4000;
    private static final int MAX_SCAN_FILES = 500;
    private static final int MAX_SUMMARY_CACHE = 640;
    private static final long MAX_RECOVERY_FILE_BYTES = 32L * 1024L * 1024L;
    private static final String PUBLIC_NATIVE_SUBDIR = ".gtmb-public-native-v2";
    private static final String PUBLIC_SUFFIX = ".gtnb-public";
    private static final String NATIVE_SUFFIX = ".gtnb";
    private static final String RECOVERY_NBT_KEY_DEFAULT = "gtmbConstructionRecovery";
    private static final String RECOVERY_DIR_NAME = "gtmb-construction-recovery";
    private static final int DEFAULT_UPLOAD_KIB = 128;
    private static final int DEFAULT_DOWNLOAD_KIB = 512;
    private static final int DEFAULT_QUOTA = 10;
    private static final int DEFAULT_CACHE_SLOTS = 5;

    private static final Pattern CFG_INT_UPLOAD = Pattern.compile("^\\s*I:uploadKiBPerSecond\\s*=\\s*(-?\\d+)\\s*$");
    private static final Pattern CFG_INT_DOWNLOAD = Pattern.compile("^\\s*I:downloadKiBPerSecond\\s*=\\s*(-?\\d+)\\s*$");
    private static final Pattern CFG_INT_QUOTA = Pattern.compile("^\\s*I:maxUploadsPerPlayer\\s*=\\s*(-?\\d+)\\s*$");
    private static final Pattern CFG_INT_SLOTS = Pattern.compile("^\\s*I:privateNativeCacheSlots\\s*=\\s*(-?\\d+)\\s*$");
    private static final Pattern CFG_STR_REV = Pattern.compile("^\\s*S:revision\\s*=\\s*(.+?)\\s*$");

    private final Logger log;
    private final Path overrideLibraryDir;
    private final Path overrideConfigFile;
    private final AssetRegistry assets;

    // Probed core GTMB classes
    private final Class<?> clsGtmbApi;
    private final Class<?> clsNativeDef;
    private final Class<?> clsNativeFrame;
    private final Class<?> clsRunCursor;
    private final Class<?> clsSpatialView;
    private final Class<?> clsPairStore;
    private final Class<?> clsLibraryFacade;
    private final Class<?> clsServerLibrary;
    private final Class<?> clsLibraryEntry;
    private final Class<?> clsPublicStore;
    private final Class<?> clsPublicSlot;
    private final Class<?> clsPublicArtifact;
    private final Class<?> clsPublicPair;
    private final Class<?> clsPublicDesc;
    private final Class<?> clsConfigView;
    private final Class<?> clsWorkspace;
    private final Class<?> clsSession;
    private final Class<?> clsPlacementJobs;
    private final Class<?> clsDemolition;
    private final Class<?> clsDemolitionJob;
    private final Class<?> clsDemolitionCursor;
    private final Class<?> clsAeOrders;
    private final Class<?> clsAeOrder;
    private final Class<?> clsAeRequest;
    private final Class<?> clsJournal;
    private final Class<?> clsMetrics;

    // Cached API methods
    private final Method mApiContractVer;
    private final Method mApiIsEngineOwner;
    private final Method mApiEngineOwnerModId;

    // Cached NativeBlueprintDefinition methods & fields
    private final Method mDefOpen;
    private final Method mDefHasMagic;
    private final Method mDefMetadata;
    private final Method mDefFrame;
    private final Method mDefElementCount;
    private final Method mDefCells;
    private final Method mDefLayerYs;
    private final Method mDefRevision;
    private final Method mDefElement;
    private final Method mDefLayerCursor;
    private final Method mDefSpatial;
    private final Method mDefClose;

    private final Field fFrameMinX;
    private final Field fFrameMinY;
    private final Field fFrameMinZ;
    private final Field fFrameAnchorX;
    private final Field fFrameAnchorY;
    private final Field fFrameAnchorZ;
    private final Field fFrameSizeX;
    private final Field fFrameSizeY;
    private final Field fFrameSizeZ;

    private final Method mCursorNext;
    private final Method mCursorStart;
    private final Method mCursorLength;
    private final Method mCursorElement;
    private final Method mCursorY;
    private final Method mCursorX;
    private final Method mCursorZ;
    private final Method mCursorClose;

    private final Method mSpatialCounts;
    private final Method mSpatialElement;

    // NativeBlueprintPairStore
    private final Method mPairActive;

    // HologramLibraryFacade & HologramServerLibrary
    private final Method mFacadeBackend;
    private final Method mFacadeBlueprintDir;
    private final Method mFacadeEnabled;
    private final Field fLibPublished;
    private final Field fLibNativePublic;
    private final Field fLibDirectory;
    private final Field fLibStoredBytes;
    private final Field fLibCatalogRevision;
    private final Field fLibActiveDownloads;
    private final Field fLibActiveUploads;
    private final Field fLibReady;
    private final Field fLibLoadFailure;
    private final Method mLibConfig;
    private final Method mLibAvailable;
    private final Method mLibUnavailableMessage;
    private final Method mLibChangeConfig;

    // HologramServerLibrary$Entry
    private final Method mEntryId;
    private final Method mEntryName;
    private final Method mEntryAuthor;
    private final Method mEntryCells;
    private final Method mEntryStructures;
    private final Method mEntryVersion;
    private final Field fEntryOwner;
    private final Field fEntryUploadedBy;
    private final Field fEntryBytes;
    private final Field fEntryHash;
    private final Field fEntryRevision;
    private final Field fEntryNativeSlot;

    // HologramNativePublicStore & Artifact
    private final Constructor<?> cPublicStore;
    private final Method mPublicStoreLoad;
    private final Method mPublicStoreDownload;
    private final Method mSlotId;
    private final Method mSlotUploader;
    private final Method mSlotRevision;
    private final Method mSlotDigest;
    private final Method mSlotLabel;
    private final Method mSlotBytes;
    private final Method mArtifactDecode;
    private final Method mPairSource;
    private final Method mPairCover;
    private final Method mDescName;
    private final Method mDescAuthor;
    private final Method mDescVersion;
    private final Method mDescCells;
    private final Method mDescStructures;

    // HologramLibraryConfig$View
    private final Field fViewUploadKiB;
    private final Field fViewDownloadKiB;
    private final Field fViewMaxUploads;
    private final Field fViewNativeCacheSlots;
    private final Field fViewRevision;

    // Jobs, Demolition, AE Orders, Journal, Metrics
    private final Field fWorkspaceSessions;
    private final Field fSessPlayer;
    private final Field fSessId;
    private final Field fSessDim;
    private final Field fSessX;
    private final Field fSessY;
    private final Field fSessZ;
    private final Field fSessJob;
    private final Field fSessCursor;
    private final Field fSessCompleted;
    private final Field fSessMissing;
    private final Field fSessProtected;
    private final Field fSessUnsupported;
    private final Field fSessSkipped;
    private final Field fSessPhase;
    private final Field fSessProgressPhase;
    private final Field fSessPlanStatus;
    private final Field fSessExpectedBlocks;
    private final Field fSessResourceMissing;
    private final Field fSessOpen;

    private final Field fDemolitionJobs;
    private final Field fDemoPlayer;
    private final Field fDemoDim;
    private final Field fDemoRemoved;
    private final Field fDemoProtected;
    private final Field fDemoCursor;
    private final Field fDemoCursorX;
    private final Field fDemoCursorY;
    private final Field fDemoCursorZ;
    private final Method mDemoCursorDone;

    private final Field fAeOrdersMap;
    private final Field fOrderPlayer;
    private final Field fOrderId;
    private final Field fOrderSession;
    private final Field fOrderTotal;
    private final Field fOrderDone;
    private final Field fOrderReceived;
    private final Field fOrderWaiting;
    private final Field fOrderIndex;
    private final Field fOrderActive;
    private final Field fOrderState;
    private final Field fOrderStatus;
    private final Field fOrderUncertain;
    private final Field fOrderRequests;
    private final Field fRequestLabel;

    private final Field fJournalKey;
    private final Method mJournalPending;
    private final Method mMetricsSnapshot;
    private final Method mMetricsIsEnabled;

    // NBT keyset reflection helper (works across MCP/SRG mappings)
    private final Method mNbtKeySet;

    // Health state
    private final boolean available;
    private final String healthStatus;
    private final String detectedVersion;
    private final String healthDetail;

    // True LRU summary cache sized >= 600 (> MAX_SCAN_FILES = 500) to avoid thrashing
    private final Map<String, CachedSummary> summaryCache = Collections.synchronizedMap(
        new LinkedHashMap<String, CachedSummary>(128, 0.75F, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedSummary> eldest) {
                return size() > MAX_SUMMARY_CACHE;
            }
        });

    private volatile Map<String, Object> lastMainThreadLiveSnapshot;

    private static final class CachedSummary {
        final long sizeX;
        final long sizeY;
        final long sizeZ;
        final int elementCount;
        final long cells;
        final List<Integer> layerYs;
        final String revision;
        final String name;
        final String author;
        final String version;
        final String gtnhVersion;
        final String thumbnailDataUrl;

        CachedSummary(long sizeX, long sizeY, long sizeZ, int elementCount, long cells, List<Integer> layerYs,
            String revision, String name, String author, String version, String gtnhVersion, String thumbnailDataUrl) {
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.elementCount = elementCount;
            this.cells = cells;
            this.layerYs = layerYs;
            this.revision = revision;
            this.name = name;
            this.author = author;
            this.version = version;
            this.gtnhVersion = gtnhVersion;
            this.thumbnailDataUrl = thumbnailDataUrl;
        }
    }

    private static final class ResolvedSource {
        final String id;
        final Path filePath;
        final Object liveEntry;
        final Object nativeSlot;
        final Object nativePublicStore;
        final boolean isPublicWrapper;

        ResolvedSource(String id, Path filePath, Object liveEntry, Object nativeSlot,
            Object nativePublicStore, boolean isPublicWrapper) {
            this.id = id;
            this.filePath = filePath;
            this.liveEntry = liveEntry;
            this.nativeSlot = nativeSlot;
            this.nativePublicStore = nativePublicStore;
            this.isPublicWrapper = isPublicWrapper;
        }
    }

    private static final class ElementMeta {
        final int index;
        final String blockId;
        final String itemId;
        final int meta;
        final int countPerCell;
        final String itemKey;
        final String iconKey;
        final String label;
        final String role;
        final String colorHex;
        final boolean excluded;

        ElementMeta(int index, String blockId, String itemId, int meta, int countPerCell, String itemKey,
            String iconKey, String label, String role, String colorHex, boolean excluded) {
            this.index = index;
            this.blockId = blockId;
            this.itemId = itemId;
            this.meta = meta;
            this.countPerCell = countPerCell;
            this.itemKey = itemKey;
            this.iconKey = iconKey;
            this.label = label;
            this.role = role;
            this.colorHex = colorHex;
            this.excluded = excluded;
        }
    }

    public static GtmbReflectBridge create(Logger log) {
        return new GtmbReflectBridge(log, null, null, null);
    }

    public static GtmbReflectBridge create(Logger log, AssetRegistry assets) {
        return new GtmbReflectBridge(log, null, null, assets);
    }

    /**
     * Constructor allowing unit tests to supply explicit library and config paths.
     */
    public GtmbReflectBridge(Logger log, Path overrideLibraryDir, Path overrideConfigFile) {
        this(log, overrideLibraryDir, overrideConfigFile, null);
    }

    public GtmbReflectBridge(Logger log, Path overrideLibraryDir, Path overrideConfigFile, AssetRegistry assets) {
        this.log = log;
        this.overrideLibraryDir = overrideLibraryDir;
        this.overrideConfigFile = overrideConfigFile;
        this.assets = assets;

        this.clsGtmbApi = loadClass("com.miaokatze.gtmb.api.GTMBApi");
        this.clsNativeDef = loadClass("com.miaokatze.gtmb.hologram.gtnb.NativeBlueprintDefinition");
        this.clsNativeFrame = loadClass("com.miaokatze.gtmb.hologram.gtnb.NativeBlueprintDefinition$Frame");
        this.clsRunCursor = loadClass("com.miaokatze.gtmb.hologram.gtnb.NativeBlueprintDefinition$RunCursor");
        this.clsSpatialView = loadClass("com.miaokatze.gtmb.hologram.gtnb.NativeBlueprintSpatialView");
        this.clsPairStore = loadClass("com.miaokatze.gtmb.hologram.gtnb.NativeBlueprintPairStore");
        this.clsLibraryFacade = loadClass("com.miaokatze.gtmb.hologram.HologramLibraryFacade");
        this.clsServerLibrary = loadClass("com.miaokatze.gtmb.hologram.HologramServerLibrary");
        this.clsLibraryEntry = loadClass("com.miaokatze.gtmb.hologram.HologramServerLibrary$Entry");
        this.clsPublicStore = loadClass("com.miaokatze.gtmb.hologram.HologramNativePublicStore");
        this.clsPublicSlot = loadClass("com.miaokatze.gtmb.hologram.HologramNativePublicStore$Slot");
        this.clsPublicArtifact = loadClass("com.miaokatze.gtmb.hologram.HologramNativePublicArtifact");
        this.clsPublicPair = loadClass("com.miaokatze.gtmb.hologram.HologramNativePublicArtifact$Pair");
        this.clsPublicDesc = loadClass("com.miaokatze.gtmb.hologram.HologramNativePublicArtifact$Description");
        this.clsConfigView = loadClass("com.miaokatze.gtmb.hologram.HologramLibraryConfig$View");
        this.clsWorkspace = loadClass("com.miaokatze.gtmb.hologram.HologramWorkspace");
        this.clsSession = loadClass("com.miaokatze.gtmb.hologram.HologramSession");
        this.clsPlacementJobs = loadClass("com.miaokatze.gtmb.hologram.HologramPlacementJobs");
        this.clsDemolition = loadClass("com.miaokatze.gtmb.hologram.HologramDemolition");
        this.clsDemolitionJob = loadClass("com.miaokatze.gtmb.hologram.HologramDemolition$Job");
        this.clsDemolitionCursor = loadClass("com.miaokatze.gtmb.hologram.HologramDemolition$Cursor");
        this.clsAeOrders = loadClass("com.miaokatze.gtmb.hologram.HologramAeCraftingOrders");
        this.clsAeOrder = loadClass("com.miaokatze.gtmb.hologram.HologramAeCraftingOrders$Order");
        this.clsAeRequest = loadClass("com.miaokatze.gtmb.hologram.HologramAeCraftingOrders$Request");
        this.clsJournal = loadClass("com.miaokatze.gtmb.hologram.HologramConstructionJournal");
        this.clsMetrics = loadClass("com.miaokatze.gtmb.hologram.HologramRuntimeMetrics");

        this.mApiContractVer = findMethod(clsGtmbApi, "getExtensionContractVersion");
        this.mApiIsEngineOwner = findMethod(clsGtmbApi, "isEngineOwner");
        this.mApiEngineOwnerModId = findMethod(clsGtmbApi, "getEngineOwnerModId");

        this.mDefOpen = findMethod(clsNativeDef, "open", Path.class);
        this.mDefHasMagic = findMethod(clsNativeDef, "hasMagic", Path.class);
        this.mDefMetadata = findMethod(clsNativeDef, "metadata");
        this.mDefFrame = findMethod(clsNativeDef, "frame");
        this.mDefElementCount = findMethod(clsNativeDef, "elementCount");
        this.mDefCells = findMethod(clsNativeDef, "cells");
        this.mDefLayerYs = findMethod(clsNativeDef, "layerYs");
        this.mDefRevision = findMethod(clsNativeDef, "revision");
        this.mDefElement = findMethod(clsNativeDef, "element", int.class);
        this.mDefLayerCursor = findMethod(clsNativeDef, "layerCursor", int.class);
        this.mDefSpatial = findMethod(clsNativeDef, "spatial");
        this.mDefClose = findMethod(clsNativeDef, "close");

        this.fFrameMinX = findField(clsNativeFrame, "minX");
        this.fFrameMinY = findField(clsNativeFrame, "minY");
        this.fFrameMinZ = findField(clsNativeFrame, "minZ");
        this.fFrameAnchorX = findField(clsNativeFrame, "anchorX");
        this.fFrameAnchorY = findField(clsNativeFrame, "anchorY");
        this.fFrameAnchorZ = findField(clsNativeFrame, "anchorZ");
        this.fFrameSizeX = findField(clsNativeFrame, "sizeX");
        this.fFrameSizeY = findField(clsNativeFrame, "sizeY");
        this.fFrameSizeZ = findField(clsNativeFrame, "sizeZ");

        this.mCursorNext = findMethod(clsRunCursor, "next");
        this.mCursorStart = findMethod(clsRunCursor, "start");
        this.mCursorLength = findMethod(clsRunCursor, "length");
        this.mCursorElement = findMethod(clsRunCursor, "element");
        this.mCursorY = findMethod(clsRunCursor, "y");
        this.mCursorX = findMethod(clsRunCursor, "x", long.class);
        this.mCursorZ = findMethod(clsRunCursor, "z", long.class);
        this.mCursorClose = findMethod(clsRunCursor, "close");

        this.mSpatialCounts = findMethod(clsSpatialView, "counts");
        this.mSpatialElement = findMethod(clsSpatialView, "element", long.class);

        this.mPairActive = findMethod(clsPairStore, "active", Path.class);

        this.mFacadeBackend = findMethod(clsLibraryFacade, "backend");
        this.mFacadeBlueprintDir = findMethod(clsLibraryFacade, "blueprintDirectory");
        this.mFacadeEnabled = findMethod(clsLibraryFacade, "enabled");

        this.fLibPublished = findField(clsServerLibrary, "published");
        this.fLibNativePublic = findField(clsServerLibrary, "nativePublic");
        this.fLibDirectory = findField(clsServerLibrary, "directory");
        this.fLibStoredBytes = findField(clsServerLibrary, "storedBytes");
        this.fLibCatalogRevision = findField(clsServerLibrary, "catalogRevision");
        this.fLibActiveDownloads = findField(clsServerLibrary, "activeDownloads");
        this.fLibActiveUploads = findField(clsServerLibrary, "activeUploads");
        this.fLibReady = findField(clsServerLibrary, "ready");
        this.fLibLoadFailure = findField(clsServerLibrary, "loadFailure");
        this.mLibConfig = findMethod(clsServerLibrary, "config");
        this.mLibAvailable = findMethod(clsServerLibrary, "available");
        this.mLibUnavailableMessage = findMethod(clsServerLibrary, "unavailableMessage");
        this.mLibChangeConfig = findMethod(
            clsServerLibrary, "changeConfig", boolean.class, long.class, int.class, int.class, int.class);

        this.mEntryId = findMethod(clsLibraryEntry, "id");
        this.mEntryName = findMethod(clsLibraryEntry, "name");
        this.mEntryAuthor = findMethod(clsLibraryEntry, "author");
        this.mEntryCells = findMethod(clsLibraryEntry, "cells");
        this.mEntryStructures = findMethod(clsLibraryEntry, "structures");
        this.mEntryVersion = findMethod(clsLibraryEntry, "version");
        this.fEntryOwner = findField(clsLibraryEntry, "owner");
        this.fEntryUploadedBy = findField(clsLibraryEntry, "uploadedBy");
        this.fEntryBytes = findField(clsLibraryEntry, "bytes");
        this.fEntryHash = findField(clsLibraryEntry, "hash");
        this.fEntryRevision = findField(clsLibraryEntry, "revision");
        this.fEntryNativeSlot = findField(clsLibraryEntry, "nativeSlot");

        this.cPublicStore = findConstructor(clsPublicStore, Path.class);
        this.mPublicStoreLoad = findMethod(clsPublicStore, "load", Path.class);
        this.mPublicStoreDownload = findMethod(clsPublicStore, "download", clsPublicSlot);
        this.mSlotId = findMethod(clsPublicSlot, "id");
        this.mSlotUploader = findMethod(clsPublicSlot, "uploader");
        this.mSlotRevision = findMethod(clsPublicSlot, "revision");
        this.mSlotDigest = findMethod(clsPublicSlot, "digest");
        this.mSlotLabel = findMethod(clsPublicSlot, "label");
        this.mSlotBytes = findMethod(clsPublicSlot, "bytes");
        this.mArtifactDecode = findMethod(clsPublicArtifact, "decode", byte[].class);
        this.mPairSource = findMethod(clsPublicPair, "source");
        this.mPairCover = findMethod(clsPublicPair, "cover");
        this.mDescName = findMethod(clsPublicDesc, "name");
        this.mDescAuthor = findMethod(clsPublicDesc, "author");
        this.mDescVersion = findMethod(clsPublicDesc, "version");
        this.mDescCells = findMethod(clsPublicDesc, "cells");
        this.mDescStructures = findMethod(clsPublicDesc, "structures");

        this.fViewUploadKiB = findField(clsConfigView, "uploadKiB");
        this.fViewDownloadKiB = findField(clsConfigView, "downloadKiB");
        this.fViewMaxUploads = findField(clsConfigView, "maxUploads");
        this.fViewNativeCacheSlots = findField(clsConfigView, "nativeCacheSlots");
        this.fViewRevision = findField(clsConfigView, "revision");

        this.fWorkspaceSessions = findField(clsWorkspace, "SESSIONS");
        this.fSessPlayer = findField(clsSession, "player");
        this.fSessId = findField(clsSession, "id");
        this.fSessDim = findField(clsSession, "dimension");
        this.fSessX = findField(clsSession, "x");
        this.fSessY = findField(clsSession, "y");
        this.fSessZ = findField(clsSession, "z");
        this.fSessJob = findField(clsSession, "job");
        this.fSessCursor = findField(clsSession, "cursor");
        this.fSessCompleted = findField(clsSession, "completed");
        this.fSessMissing = findField(clsSession, "jobMissingCells");
        this.fSessProtected = findField(clsSession, "jobProtectedCells");
        this.fSessUnsupported = findField(clsSession, "jobUnsupportedCells");
        this.fSessSkipped = findField(clsSession, "jobSkippedCells");
        this.fSessPhase = findField(clsSession, "phase");
        this.fSessProgressPhase = findField(clsSession, "progressPhase");
        this.fSessPlanStatus = findField(clsSession, "planStatus");
        this.fSessExpectedBlocks = findField(clsSession, "expectedBlocks");
        this.fSessResourceMissing = findField(clsSession, "blueprintResourceMissing");
        this.fSessOpen = findField(clsSession, "open");

        this.fDemolitionJobs = findField(clsDemolition, "JOBS");
        this.fDemoPlayer = findField(clsDemolitionJob, "player");
        this.fDemoDim = findField(clsDemolitionJob, "dimension");
        this.fDemoRemoved = findField(clsDemolitionJob, "removed");
        this.fDemoProtected = findField(clsDemolitionJob, "protectedCount");
        this.fDemoCursor = findField(clsDemolitionJob, "cursor");
        this.fDemoCursorX = findField(clsDemolitionCursor, "x");
        this.fDemoCursorY = findField(clsDemolitionCursor, "y");
        this.fDemoCursorZ = findField(clsDemolitionCursor, "z");
        this.mDemoCursorDone = findMethod(clsDemolitionCursor, "done");

        this.fAeOrdersMap = findField(clsAeOrders, "ORDERS");
        this.fOrderPlayer = findField(clsAeOrder, "player");
        this.fOrderId = findField(clsAeOrder, "id");
        this.fOrderSession = findField(clsAeOrder, "session");
        this.fOrderTotal = findField(clsAeOrder, "total");
        this.fOrderDone = findField(clsAeOrder, "done");
        this.fOrderReceived = findField(clsAeOrder, "received");
        this.fOrderWaiting = findField(clsAeOrder, "waiting");
        this.fOrderIndex = findField(clsAeOrder, "index");
        this.fOrderActive = findField(clsAeOrder, "active");
        this.fOrderState = findField(clsAeOrder, "state");
        this.fOrderStatus = findField(clsAeOrder, "status");
        this.fOrderUncertain = findField(clsAeOrder, "uncertainDelivery");
        this.fOrderRequests = findField(clsAeOrder, "requests");
        this.fRequestLabel = findField(clsAeRequest, "label");

        this.fJournalKey = findField(clsJournal, "KEY");
        this.mJournalPending = findMethod(clsJournal, "pending", EntityPlayer.class);
        this.mMetricsSnapshot = findMethod(clsMetrics, "snapshot");
        this.mMetricsIsEnabled = findMethod(clsMetrics, "isEnabled");

        Method keySetMethod = findMethod(NBTTagCompound.class, "func_150296_c");
        if (keySetMethod == null) {
            keySetMethod = findMethod(NBTTagCompound.class, "getKeySet");
        }
        this.mNbtKeySet = keySetMethod;

        this.detectedVersion = detectGtmbModVersion();

        boolean coreProbesOk = clsGtmbApi != null
            && clsNativeDef != null
            && clsServerLibrary != null
            && clsPlacementJobs != null
            && clsJournal != null;
        boolean partialProbesOk = clsGtmbApi != null || clsNativeDef != null || clsServerLibrary != null;

        this.available = coreProbesOk;
        if (coreProbesOk) {
            this.healthStatus = "ACTIVE";
            int contractVer = invokeInt(mApiContractVer, null, 0);
            String ownerMod = invokeStr(mApiEngineOwnerModId, null, "gtmb");
            boolean ownerFlag = invokeBool(mApiIsEngineOwner, null, false);
            this.healthDetail = "GTMB reflection bridge active (contract=" + contractVer
                + ", engineOwner=" + ownerMod + "/" + ownerFlag + ")";
        } else if (partialProbesOk) {
            this.healthStatus = "FALLBACK";
            this.healthDetail = "Partial GTMB classes resolved (api=" + (clsGtmbApi != null)
                + ", nativeDef=" + (clsNativeDef != null)
                + ", serverLib=" + (clsServerLibrary != null)
                + ", placementJobs=" + (clsPlacementJobs != null)
                + ", journal=" + (clsJournal != null) + ")";
        } else {
            this.healthStatus = "FAILED";
            this.healthDetail = "GTMB mod classes not found; running disk-only fallback";
        }
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    @Override
    public String getHealthStatus() {
        return healthStatus;
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        return healthDetail;
    }

    // ---- 1. Public Blueprint Library ----

    @Override
    public Map<String, Object> snapshotLiveLibraryOnMainThread() {
        Path libDir = resolveLibraryDirectory();
        Path publicNativeDir = libDir != null ? libDir.resolve(PUBLIC_NATIVE_SUBDIR) : null;
        Object liveLibrary = getLiveServerLibrary();
        Map<String, Object> configMap = readLibraryConfig(liveLibrary);

        Map<String, Map<String, Object>> liveCards = new LinkedHashMap<String, Map<String, Object>>();
        if (liveLibrary != null && fLibPublished != null) {
            Object rawMap = getField(fLibPublished, liveLibrary);
            Object nativePublicStore = getField(fLibNativePublic, liveLibrary);
            if (rawMap instanceof Map) {
                Map<?, ?> published = (Map<?, ?>) rawMap;
                int count = 0;
                for (Map.Entry<?, ?> e : published.entrySet()) {
                    if (count >= MAX_SCAN_FILES) break;
                    Object entry = e.getValue();
                    if (entry == null) continue;
                    Map<String, Object> card = buildCardFromLiveEntry(entry, nativePublicStore, libDir, publicNativeDir);
                    if (card != null) {
                        String id = strVal(card.get("id"));
                        if (!id.isEmpty()) {
                            liveCards.put(id, card);
                            count++;
                        }
                    }
                }
            }
        }

        String unavailMsg = "";
        if (liveLibrary != null && mLibAvailable != null && !invokeBool(mLibAvailable, liveLibrary, true)) {
            unavailMsg = invokeStr(mLibUnavailableMessage, liveLibrary, "");
        }
        if (unavailMsg.isEmpty() && liveLibrary != null) {
            unavailMsg = strVal(getField(fLibLoadFailure, liveLibrary));
        }

        Map<String, Object> snap = new LinkedHashMap<String, Object>();
        snap.put("liveBackend", Boolean.valueOf(liveLibrary != null));
        snap.put("libraryReady", Boolean.valueOf(liveLibrary != null
            ? boolField(fLibReady, liveLibrary, true)
            : (libDir != null && Files.isDirectory(libDir))));
        snap.put("activeUploads", Integer.valueOf(liveLibrary != null ? intField(fLibActiveUploads, liveLibrary, 0) : 0));
        snap.put("activeDownloads", Integer.valueOf(liveLibrary != null ? intField(fLibActiveDownloads, liveLibrary, 0) : 0));
        snap.put("catalogRevision", Long.valueOf(liveLibrary != null ? longField(fLibCatalogRevision, liveLibrary, 0L) : 0L));
        snap.put("storedBytes", Long.valueOf(liveLibrary != null ? longField(fLibStoredBytes, liveLibrary, 0L) : 0L));
        snap.put("libraryDir", libDir != null ? libDir.toString() : "");
        snap.put("unavailableMessage", unavailMsg);
        snap.put("config", configMap);
        snap.put("liveCards", liveCards);
        this.lastMainThreadLiveSnapshot = snap;
        return snap;
    }

    @Override
    public Map<String, Object> scanPublicLibrary(String query) {
        return scanPublicLibraryWithSnapshot(query, this.lastMainThreadLiveSnapshot);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> scanPublicLibraryWithSnapshot(String query, Map<String, Object> liveSnapshot) {
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        Path libDir = resolveLibraryDirectorySafe(liveSnapshot);
        Path publicNativeDir = libDir != null ? libDir.resolve(PUBLIC_NATIVE_SUBDIR) : null;

        Map<String, Object> configMap;
        if (liveSnapshot != null && liveSnapshot.get("config") instanceof Map) {
            configMap = new LinkedHashMap<String, Object>((Map<String, Object>) liveSnapshot.get("config"));
        } else {
            configMap = readLibraryConfig(null);
        }

        Map<String, Map<String, Object>> byId = new LinkedHashMap<String, Map<String, Object>>();
        long totalDiskBytes = 0L;
        long totalCells = 0L;

        // Source A: Pre-captured main-thread HologramServerLibrary snapshot (never touch live map off main thread)
        if (liveSnapshot != null && liveSnapshot.get("liveCards") instanceof Map) {
            Map<?, ?> liveCards = (Map<?, ?>) liveSnapshot.get("liveCards");
            for (Map.Entry<?, ?> e : liveCards.entrySet()) {
                if (byId.size() >= MAX_SCAN_FILES) break;
                if (e.getKey() != null && e.getValue() instanceof Map) {
                    byId.put(String.valueOf(e.getKey()), new LinkedHashMap<String, Object>((Map<String, Object>) e.getValue()));
                }
            }
        }

        // Source B: Disk scan of MiaoBlueprints/.gtmb-public-native-v2/ and MiaoBlueprints/
        scanDiskDirectory(publicNativeDir, libDir, true, byId);
        scanDiskDirectory(libDir, libDir, false, byId);

        // Optional NativeBlueprintPairStore catalog entries
        if (libDir != null && mPairActive != null) {
            scanPairStoreDirectory(libDir, byId);
        }

        List<Map<String, Object>> allEntries = new ArrayList<Map<String, Object>>(byId.values());
        Collections.sort(allEntries, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                String na = strVal(a.get("name")).toLowerCase(Locale.ROOT);
                String nb = strVal(b.get("name")).toLowerCase(Locale.ROOT);
                int c = na.compareTo(nb);
                if (c != 0) return c;
                return strVal(a.get("id")).compareTo(strVal(b.get("id")));
            }
        });

        List<Map<String, Object>> filtered = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < allEntries.size(); i++) {
            Map<String, Object> card = allEntries.get(i);
            totalDiskBytes += longVal(card.get("bytes"), 0L);
            totalCells += longVal(card.get("cells"), 0L);
            if (q.isEmpty() || matchesQuery(card, q)) {
                filtered.add(card);
            }
        }

        boolean liveBackend = liveSnapshot != null && Boolean.TRUE.equals(liveSnapshot.get("liveBackend"));
        boolean libraryReady = liveSnapshot != null && liveSnapshot.containsKey("libraryReady")
            ? Boolean.TRUE.equals(liveSnapshot.get("libraryReady"))
            : (libDir != null && Files.isDirectory(libDir));
        int activeUploads = liveSnapshot != null ? (int) longVal(liveSnapshot.get("activeUploads"), 0L) : 0;
        int activeDownloads = liveSnapshot != null ? (int) longVal(liveSnapshot.get("activeDownloads"), 0L) : 0;
        long catalogRevision = liveSnapshot != null ? longVal(liveSnapshot.get("catalogRevision"), 0L) : 0L;
        long liveStoredBytes = liveSnapshot != null ? longVal(liveSnapshot.get("storedBytes"), 0L) : 0L;
        String unavailMsg = liveSnapshot != null ? strVal(liveSnapshot.get("unavailableMessage")) : "";

        Map<String, Object> stats = new LinkedHashMap<String, Object>();
        stats.put("totalBlueprints", Integer.valueOf(allEntries.size()));
        stats.put("matchedBlueprints", Integer.valueOf(filtered.size()));
        stats.put("totalBytes", Long.valueOf(totalDiskBytes));
        stats.put("totalCells", Long.valueOf(totalCells));
        stats.put("liveBackend", Boolean.valueOf(liveBackend));
        stats.put("libraryReady", Boolean.valueOf(libraryReady));
        stats.put("activeUploads", Integer.valueOf(activeUploads));
        stats.put("activeDownloads", Integer.valueOf(activeDownloads));
        stats.put("catalogRevision", Long.valueOf(catalogRevision));
        stats.put("storedBytes", Long.valueOf(Math.max(totalDiskBytes, liveStoredBytes)));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(available));
        out.put("version", detectedVersion);
        out.put("healthStatus", healthStatus);
        out.put("libraryDir", libDir != null ? libDir.toString() : "");
        out.put("unavailableMessage", unavailMsg);
        out.put("blueprints", filtered);
        out.put("total", Integer.valueOf(filtered.size()));
        out.put("stats", stats);
        out.put("config", configMap);
        return out;
    }

    private Path resolveLibraryDirectorySafe(Map<String, Object> liveSnapshot) {
        if (overrideLibraryDir != null) {
            return overrideLibraryDir;
        }
        if (liveSnapshot != null) {
            String dir = strVal(liveSnapshot.get("libraryDir"));
            if (!dir.isEmpty()) {
                return Paths.get(dir);
            }
        }
        return resolveLibraryDirectory();
    }

    // ---- 2. Blueprint Detail, Layer Preview & BOM ----

    @Override
    public Map<String, Object> loadBlueprintDetail(String id, Integer layerY) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (id == null || id.trim().isEmpty()) {
            out.put("ok", Boolean.FALSE);
            out.put("found", Boolean.FALSE);
            out.put("message", "缺少蓝图 id");
            return out;
        }
        String cleanId = id.trim();
        Path libDir = resolveLibraryDirectory();
        Path publicNativeDir = libDir != null ? libDir.resolve(PUBLIC_NATIVE_SUBDIR) : null;
        ResolvedSource src = resolveBlueprintSource(cleanId, libDir, publicNativeDir);
        if (src == null) {
            out.put("ok", Boolean.FALSE);
            out.put("found", Boolean.FALSE);
            out.put("id", cleanId);
            out.put("message", "未找到指定公共蓝图: " + cleanId);
            return out;
        }

        String thumbnailDataUrl = "";
        Path tempFile = null;
        Object def = null;
        try {
            Path openPath = null;
            if (src.isPublicWrapper) {
                byte[] wrapperBytes = downloadPublicWrapperBytes(src);
                if (wrapperBytes != null && wrapperBytes.length > 0 && mArtifactDecode != null) {
                    Object pair = mArtifactDecode.invoke(null, wrapperBytes);
                    if (pair != null) {
                        byte[] coverBytes = (byte[]) invokeObj(mPairCover, pair);
                        thumbnailDataUrl = encodePngDataUrl(coverBytes);
                        byte[] sourceBytes = (byte[]) invokeObj(mPairSource, pair);
                        if (sourceBytes != null && sourceBytes.length > 0) {
                            tempFile = Files.createTempFile("griddeck-gtmb-", NATIVE_SUFFIX);
                            Files.write(tempFile, sourceBytes);
                            openPath = tempFile;
                        }
                    }
                }
            } else if (src.filePath != null && Files.isRegularFile(src.filePath)) {
                openPath = src.filePath;
                thumbnailDataUrl = readPairedPngDataUrl(src.filePath, libDir);
            }

            if (thumbnailDataUrl.isEmpty() && src.filePath != null) {
                thumbnailDataUrl = readPairedPngDataUrl(src.filePath, libDir);
            }

            if (openPath != null && mDefOpen != null) {
                def = mDefOpen.invoke(null, openPath);
            }

            if (def == null) {
                // Graceful metadata-only fallback when NativeBlueprintDefinition cannot be opened
                out.put("ok", Boolean.TRUE);
                out.put("found", Boolean.TRUE);
                out.put("id", cleanId);
                out.put("nativeParsed", Boolean.FALSE);
                out.put("thumbnailDataUrl", thumbnailDataUrl);
                out.put("metadata", buildFallbackMetadata(src));
                out.put("frame", emptyFrameMap());
                out.put("layerYs", Collections.emptyList());
                out.put("selectedLayerY", layerY);
                out.put("elementCount", Integer.valueOf(0));
                out.put("cells", Long.valueOf(0L));
                out.put("revision", "");
                out.put("bom", Collections.emptyList());
                out.put("voxels", Collections.emptyList());
                out.put("voxelTotalInScope", Long.valueOf(0L));
                out.put("voxelSampled", Boolean.FALSE);
                out.put("message", "当前运行环境未加载原生蓝图解析器或文件非原生 .gtnb 格式");
                return out;
            }

            JsonObject metaJson = (JsonObject) invokeObj(mDefMetadata, def);
            Map<String, Object> metadata = jsonObjectToMap(metaJson);
            if (src.liveEntry != null) {
                putIfAbsent(metadata, "id", invokeStr(mEntryId, src.liveEntry, cleanId));
                putIfAbsent(metadata, "name", invokeStr(mEntryName, src.liveEntry, cleanId));
                putIfAbsent(metadata, "authorName", invokeStr(mEntryAuthor, src.liveEntry, ""));
                putIfAbsent(metadata, "uploadedBy", strVal(getField(fEntryUploadedBy, src.liveEntry)));
                putIfAbsent(metadata, "gtmbVersion", invokeStr(mEntryVersion, src.liveEntry, ""));
            }

            Object frameObj = invokeObj(mDefFrame, def);
            Map<String, Object> frameMap = readFrameMap(frameObj);
            int elementCount = invokeInt(mDefElementCount, def, 0);
            long totalCells = invokeLong(mDefCells, def, 0L);
            String revision = invokeStr(mDefRevision, def, "");
            List<Integer> layerYs = readLayerYs(def);

            // Parse element dictionary
            ElementMeta[] elements = readElementDictionary(def, elementCount);

            // Build aggregated BOM (prefer O(elements) spatial.counts() histogram)
            List<Map<String, Object>> bom = buildBom(def, elements, layerYs);

            // Sample preview voxels (<= 4000 points capped)
            Integer effectiveLayer = (layerY != null && layerYs.contains(layerY)) ? layerY : null;
            VoxelSampleResult sampled = sampleVoxels(def, elements, layerYs, effectiveLayer, totalCells);

            out.put("ok", Boolean.TRUE);
            out.put("found", Boolean.TRUE);
            out.put("nativeParsed", Boolean.TRUE);
            out.put("id", cleanId);
            out.put("revision", revision);
            out.put("elementCount", Integer.valueOf(elementCount));
            out.put("cells", Long.valueOf(totalCells));
            out.put("metadata", metadata);
            out.put("frame", frameMap);
            out.put("layerYs", layerYs);
            out.put("selectedLayerY", effectiveLayer);
            out.put("thumbnailDataUrl", thumbnailDataUrl);
            out.put("bom", bom);
            out.put("voxels", sampled.voxels);
            out.put("voxelTotalInScope", Long.valueOf(sampled.totalInScope));
            out.put("voxelSampled", Boolean.valueOf(sampled.sampled));
            return out;
        } catch (Throwable t) {
            if (log != null) {
                log.warn("[GridDeck/GTMB] Failed to load blueprint detail '{}': {}", cleanId, t.toString());
            }
            out.put("ok", Boolean.FALSE);
            out.put("found", Boolean.TRUE);
            out.put("id", cleanId);
            out.put("message", "解析蓝图失败: " + safeErrorMessage(t));
            return out;
        } finally {
            closeNativeDef(def);
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // ignore cleanup failure
                }
            }
        }
    }

    // ---- 3. Active Construction / Demolition / AE Orders & Metrics ----

    @Override
    public Map<String, Object> queryJobsAndMetrics() {
        List<Map<String, Object>> placementJobs = readPlacementJobs();
        List<Map<String, Object>> demolitionJobs = readDemolitionJobs();
        List<Map<String, Object>> aeOrders = readAeCraftingOrders();
        Map<String, Object> runtimeMetrics = readRuntimeMetrics();

        Object liveLib = getLiveServerLibrary();
        Map<String, Object> libraryStats = new LinkedHashMap<String, Object>();
        libraryStats.put("activeUploads", Integer.valueOf(liveLib != null ? intField(fLibActiveUploads, liveLib, 0) : 0));
        libraryStats.put("activeDownloads", Integer.valueOf(liveLib != null ? intField(fLibActiveDownloads, liveLib, 0) : 0));
        libraryStats.put("storedBytes", Long.valueOf(liveLib != null ? longField(fLibStoredBytes, liveLib, 0L) : 0L));
        libraryStats.put("catalogRevision", Long.valueOf(liveLib != null ? longField(fLibCatalogRevision, liveLib, 0L) : 0L));
        libraryStats.put("ready", Boolean.valueOf(liveLib != null && boolField(fLibReady, liveLib, false)));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(available));
        out.put("placementJobs", placementJobs);
        out.put("demolitionJobs", demolitionJobs);
        out.put("aeOrders", aeOrders);
        out.put("runtimeMetrics", runtimeMetrics);
        out.put("libraryTransferStats", libraryStats);
        out.put("ts", Long.valueOf(System.currentTimeMillis()));
        return out;
    }

    // ---- 4. Crash-Recovery Receipts ----

    @Override
    public Map<String, Object> queryRecoveryReceipts() {
        List<Map<String, Object>> receipts = new ArrayList<Map<String, Object>>();
        String journalKey = RECOVERY_NBT_KEY_DEFAULT;
        if (fJournalKey != null) {
            Object v = getField(fJournalKey, null);
            if (v instanceof String && !((String) v).isEmpty()) {
                journalKey = (String) v;
            }
        }

        // Source A: Online players' PlayerPersisted.gtmbConstructionRecovery
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.getConfigurationManager() != null
                && server.getConfigurationManager().playerEntityList != null) {
                @SuppressWarnings("unchecked")
                List<EntityPlayerMP> players = (List<EntityPlayerMP>) server.getConfigurationManager().playerEntityList;
                for (int i = 0; i < players.size(); i++) {
                    EntityPlayerMP p = players.get(i);
                    if (p == null) continue;
                    NBTTagCompound entityData = p.getEntityData();
                    NBTTagCompound persisted = entityData != null ? entityData.getCompoundTag("PlayerPersisted") : null;
                    boolean hasTag = persisted != null && persisted.hasKey(journalKey);
                    boolean pendingFlag = false;
                    if (mJournalPending != null) {
                        pendingFlag = invokeBool(mJournalPending, null, false, p);
                    }
                    if (hasTag || pendingFlag) {
                        NBTTagCompound recTag = hasTag ? persisted.getCompoundTag(journalKey) : new NBTTagCompound();
                        Map<String, Object> row = parseRecoveryTag(
                            recTag,
                            "player_nbt",
                            p.getCommandSenderName(),
                            p.getUniqueID() != null ? p.getUniqueID().toString() : "",
                            "",
                            0L,
                            0L);
                        row.put("online", Boolean.TRUE);
                        row.put("pending", Boolean.valueOf(pendingFlag || hasTag));
                        receipts.add(row);
                    }
                }
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[GridDeck/GTMB] Online recovery inspection skipped: {}", t.toString());
            }
        }

        // Source B: Disk files under <worldSaveDir>/gtmb-construction-recovery/
        Path recoveryDir = resolveRecoveryDir();
        if (recoveryDir != null && Files.isDirectory(recoveryDir) && !Files.isSymbolicLink(recoveryDir)) {
            DirectoryStream<Path> ds = null;
            try {
                ds = Files.newDirectoryStream(recoveryDir);
                int count = 0;
                for (Path p : ds) {
                    if (count >= 200) break;
                    if (p == null || Files.isSymbolicLink(p) || !Files.isRegularFile(p)) continue;
                    long size = Files.size(p);
                    long mtime = Files.getLastModifiedTime(p).toMillis();
                    String fileName = p.getFileName() != null ? p.getFileName().toString() : "";
                    NBTTagCompound tag = readCompressedNbtSafe(p, size);
                    Map<String, Object> row = parseRecoveryTag(
                        tag,
                        "disk_file",
                        tag != null ? tag.getString("playerName") : "",
                        tag != null ? tag.getString("player") : stripExtension(fileName),
                        fileName,
                        size,
                        mtime);
                    row.put("online", Boolean.FALSE);
                    row.put("pending", Boolean.valueOf(tag == null || !tag.getBoolean("settled")));
                    receipts.add(row);
                    count++;
                }
            } catch (Throwable t) {
                if (log != null) {
                    log.debug("[GridDeck/GTMB] Disk recovery directory scan failed: {}", t.toString());
                }
            } finally {
                closeQuietly(ds);
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(available));
        out.put("journalKey", journalKey);
        out.put("recoveryDir", recoveryDir != null ? recoveryDir.toString() : "");
        out.put("receipts", receipts);
        out.put("total", Integer.valueOf(receipts.size()));
        out.put("ts", Long.valueOf(System.currentTimeMillis()));
        return out;
    }

    // ---- 5. OP Library Config Update ----

    @Override
    public Map<String, Object> updateLibraryConfig(int uploadKiB, int downloadKiB, int quota, String actor) {
        String command = "gtmblibrary set " + uploadKiB + " " + downloadKiB + " " + quota;
        List<String> lines = new ArrayList<String>();
        boolean executed = false;
        String methodUsed = "none";

        // Path A: Execute /gtmblibrary set <uploadKiB> <downloadKiB> <quota> via ExtCommandUtil
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.getCommandManager() != null) {
                final String senderName = "GridDeck:" + (actor != null && !actor.isEmpty() ? actor : "OP");
                ExtCommandUtil.CommandExecResult exec = ExtCommandUtil.execute(server, senderName, command);
                lines.addAll(exec.lines);
                if (exec.ok) {
                    boolean looksFailed = false;
                    for (int i = 0; i < exec.lines.size(); i++) {
                        String ln = exec.lines.get(i).toLowerCase(Locale.ROOT);
                        if (ln.contains("dedicated server required")
                            || ln.contains("still loading")
                            || ln.contains("operator level 4")) {
                            looksFailed = true;
                            break;
                        }
                    }
                    if (!looksFailed) {
                        executed = true;
                        methodUsed = "command";
                    }
                } else if (!exec.errorReason.isEmpty() && lines.isEmpty()) {
                    lines.add(exec.errorReason);
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            lines.add("command error: " + safeErrorMessage(t));
        }

        // Path B: Direct reflection fallback on live HologramServerLibrary.changeConfig(...)
        if (!executed) {
            Object liveLib = getLiveServerLibrary();
            if (liveLib != null && mLibChangeConfig != null) {
                try {
                    long curRev = 0L;
                    Map<String, Object> curCfg = readLibraryConfig(liveLib);
                    curRev = longVal(curCfg.get("revision"), 0L);
                    mLibChangeConfig.invoke(
                        liveLib,
                        Boolean.TRUE,
                        Long.valueOf(curRev),
                        Integer.valueOf(uploadKiB),
                        Integer.valueOf(downloadKiB),
                        Integer.valueOf(quota));
                    executed = true;
                    methodUsed = "reflection";
                    lines.add("Updated via HologramServerLibrary.changeConfig");
                } catch (Throwable t) {
                    lines.add("reflection error: " + safeErrorMessage(t));
                }
            }
        }

        // Path C: Config file fallback (config/gtmb/server-blueprint-library.cfg)
        if (!executed) {
            Path cfgFile = resolveConfigFile();
            if (cfgFile != null) {
                try {
                    writeLibraryConfigFile(cfgFile, uploadKiB, downloadKiB, quota);
                    executed = true;
                    methodUsed = "config_file";
                    lines.add("Updated " + cfgFile.toString());
                } catch (Throwable t) {
                    lines.add("config file error: " + safeErrorMessage(t));
                }
            }
        }

        Map<String, Object> latestConfig = readLibraryConfig(getLiveServerLibrary());
        if (executed) {
            // Reflect requested values immediately if async library worker hasn't persisted yet
            latestConfig.put("uploadKiBPerSecond", Integer.valueOf(uploadKiB));
            latestConfig.put("downloadKiBPerSecond", Integer.valueOf(downloadKiB));
            latestConfig.put("maxUploadsPerPlayer", Integer.valueOf(quota));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(executed));
        out.put("method", methodUsed);
        out.put("command", "/" + command);
        out.put("lines", lines);
        out.put("config", latestConfig);
        return out;
    }

    // ---- Internal Helpers: Library Scanning ----

    private Object getLiveServerLibrary() {
        if (mFacadeBackend == null) return null;
        try {
            return mFacadeBackend.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private Path resolveLibraryDirectory() {
        if (overrideLibraryDir != null) {
            return overrideLibraryDir;
        }
        Object liveLib = getLiveServerLibrary();
        if (liveLib != null && fLibDirectory != null) {
            Object dir = getField(fLibDirectory, liveLib);
            if (dir instanceof Path) {
                return (Path) dir;
            }
        }
        if (mFacadeBlueprintDir != null) {
            try {
                Object dir = mFacadeBlueprintDir.invoke(null);
                if (dir instanceof Path) {
                    return (Path) dir;
                }
            } catch (Throwable ignored) {
                // fall through
            }
        }
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.getFile("MiaoBlueprints") != null) {
                return server.getFile("MiaoBlueprints").toPath();
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return Paths.get("MiaoBlueprints");
    }

    private Path resolveConfigFile() {
        if (overrideConfigFile != null) {
            return overrideConfigFile;
        }
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.getFile("config") != null) {
                return server.getFile("config").toPath().resolve("gtmb").resolve("server-blueprint-library.cfg");
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return Paths.get("config", "gtmb", "server-blueprint-library.cfg");
    }

    private Path resolveRecoveryDir() {
        try {
            File saveRoot = DimensionManager.getCurrentSaveRootDirectory();
            if (saveRoot != null) {
                return new File(saveRoot, RECOVERY_DIR_NAME).toPath();
            }
        } catch (Throwable ignored) {
            // ignore outside MC runtime
        }
        return null;
    }

    private Map<String, Object> readLibraryConfig(Object liveLibrary) {
        int uploadKiB = DEFAULT_UPLOAD_KIB;
        int downloadKiB = DEFAULT_DOWNLOAD_KIB;
        int maxUploads = DEFAULT_QUOTA;
        int cacheSlots = DEFAULT_CACHE_SLOTS;
        long revision = 0L;
        String source = "default";

        if (liveLibrary != null && mLibConfig != null) {
            Object view = invokeObj(mLibConfig, liveLibrary);
            if (view != null) {
                uploadKiB = intField(fViewUploadKiB, view, uploadKiB);
                downloadKiB = intField(fViewDownloadKiB, view, downloadKiB);
                maxUploads = intField(fViewMaxUploads, view, maxUploads);
                cacheSlots = intField(fViewNativeCacheSlots, view, cacheSlots);
                revision = longField(fViewRevision, view, revision);
                source = "live";
            }
        }

        if ("default".equals(source)) {
            Path cfgFile = resolveConfigFile();
            if (cfgFile != null && Files.isRegularFile(cfgFile) && !Files.isSymbolicLink(cfgFile)) {
                try {
                    List<String> lines = Files.readAllLines(cfgFile, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        Matcher m = CFG_INT_UPLOAD.matcher(line);
                        if (m.matches()) {
                            uploadKiB = parseIntSafe(m.group(1), uploadKiB);
                            source = "config_file";
                            continue;
                        }
                        m = CFG_INT_DOWNLOAD.matcher(line);
                        if (m.matches()) {
                            downloadKiB = parseIntSafe(m.group(1), downloadKiB);
                            source = "config_file";
                            continue;
                        }
                        m = CFG_INT_QUOTA.matcher(line);
                        if (m.matches()) {
                            maxUploads = parseIntSafe(m.group(1), maxUploads);
                            source = "config_file";
                            continue;
                        }
                        m = CFG_INT_SLOTS.matcher(line);
                        if (m.matches()) {
                            cacheSlots = parseIntSafe(m.group(1), cacheSlots);
                            continue;
                        }
                        m = CFG_STR_REV.matcher(line);
                        if (m.matches()) {
                            revision = parseLongSafe(m.group(1), revision);
                        }
                    }
                } catch (IOException ignored) {
                    // keep defaults
                }
            }
        }

        Map<String, Object> cfg = new LinkedHashMap<String, Object>();
        cfg.put("uploadKiBPerSecond", Integer.valueOf(uploadKiB));
        cfg.put("downloadKiBPerSecond", Integer.valueOf(downloadKiB));
        cfg.put("maxUploadsPerPlayer", Integer.valueOf(maxUploads));
        cfg.put("privateNativeCacheSlots", Integer.valueOf(cacheSlots));
        cfg.put("revision", Long.valueOf(revision));
        cfg.put("source", source);
        cfg.put("dedicatedEnabled", Boolean.valueOf(mFacadeEnabled != null && invokeBool(mFacadeEnabled, null, false)));
        return cfg;
    }

    public synchronized void writeLibraryConfigFile(Path cfgFile, int uploadKiB, int downloadKiB, int quota)
        throws IOException {
        Path parent = cfgFile.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
        if (Files.isSymbolicLink(cfgFile)) {
            throw new IOException("Refusing to write symlink config file");
        }
        List<String> out;
        if (Files.isRegularFile(cfgFile)) {
            List<String> lines = Files.readAllLines(cfgFile, StandardCharsets.UTF_8);
            out = new ArrayList<String>(lines.size() + 6);
            boolean setUp = false;
            boolean setDown = false;
            boolean setQuota = false;
            boolean inSection = false;
            boolean foundSection = false;
            int sectionDepth = 0;
            int targetCloseIdx = -1;

            for (int i = 0; i < lines.size(); i++) {
                String ln = lines.get(i);
                String trimmed = ln.trim();
                int opens = countChar(ln, '{');
                int closes = countChar(ln, '}');

                if (!inSection) {
                    String lower = trimmed.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("serverblueprintlibrary") && opens > 0) {
                        inSection = true;
                        foundSection = true;
                        sectionDepth = opens - closes;
                        out.add(ln);
                        if (sectionDepth <= 0) {
                            inSection = false;
                            targetCloseIdx = out.size() - 1;
                        }
                        continue;
                    }
                    out.add(ln);
                } else {
                    int nextDepth = sectionDepth + opens - closes;
                    if (sectionDepth == 1 && nextDepth == 1) {
                        if (CFG_INT_UPLOAD.matcher(ln).matches()) {
                            out.add("    I:uploadKiBPerSecond=" + uploadKiB);
                            setUp = true;
                            continue;
                        }
                        if (CFG_INT_DOWNLOAD.matcher(ln).matches()) {
                            out.add("    I:downloadKiBPerSecond=" + downloadKiB);
                            setDown = true;
                            continue;
                        }
                        if (CFG_INT_QUOTA.matcher(ln).matches()) {
                            out.add("    I:maxUploadsPerPlayer=" + quota);
                            setQuota = true;
                            continue;
                        }
                    }
                    out.add(ln);
                    sectionDepth = nextDepth;
                    if (sectionDepth <= 0) {
                        inSection = false;
                        targetCloseIdx = out.size() - 1;
                    }
                }
            }

            if (foundSection) {
                int insertAt = targetCloseIdx >= 0 ? targetCloseIdx : out.size();
                if (!setUp) out.add(insertAt++, "    I:uploadKiBPerSecond=" + uploadKiB);
                if (!setDown) out.add(insertAt++, "    I:downloadKiBPerSecond=" + downloadKiB);
                if (!setQuota) out.add(insertAt, "    I:maxUploadsPerPlayer=" + quota);
            } else {
                if (!out.isEmpty() && !out.get(out.size() - 1).trim().isEmpty()) {
                    out.add("");
                }
                out.add("serverblueprintlibrary {");
                out.add("    I:downloadKiBPerSecond=" + downloadKiB);
                out.add("    I:maxUploadsPerPlayer=" + quota);
                out.add("    I:uploadKiBPerSecond=" + uploadKiB);
                out.add("}");
            }
        } else {
            out = new ArrayList<String>();
            out.add("# Configuration file");
            out.add("");
            out.add("serverblueprintlibrary {");
            out.add("    I:downloadKiBPerSecond=" + downloadKiB);
            out.add("    I:maxUploadsPerPlayer=" + quota);
            out.add("    I:uploadKiBPerSecond=" + uploadKiB);
            out.add("}");
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(out.get(i));
        }
        sb.append('\n');
        AtomicJsonStore.writeStringAtomic(cfgFile.toFile(), sb.toString(), true);
    }

    private static int countChar(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) n++;
        }
        return n;
    }

    private Map<String, Object> buildCardFromLiveEntry(Object entry, Object nativePublicStore,
        Path libDir, Path publicNativeDir) {
        String id = invokeStr(mEntryId, entry, "");
        if (id.isEmpty()) return null;
        String name = invokeStr(mEntryName, entry, id);
        String author = invokeStr(mEntryAuthor, entry, "");
        String uploadedBy = strVal(getField(fEntryUploadedBy, entry));
        int cells = invokeInt(mEntryCells, entry, 0);
        int structures = invokeInt(mEntryStructures, entry, 0);
        String version = invokeStr(mEntryVersion, entry, "");
        int bytes = intField(fEntryBytes, entry, 0);
        String hash = strVal(getField(fEntryHash, entry));
        Object ownerObj = getField(fEntryOwner, entry);
        String ownerUuid = ownerObj != null ? String.valueOf(ownerObj) : "";
        long revision = longField(fEntryRevision, entry, 0L);
        Object slot = getField(fEntryNativeSlot, entry);

        String cacheKey = "live|" + id + "|" + revision + "|" + hash + "|" + bytes;
        CachedSummary cached = summaryCache.get(cacheKey);
        if (cached == null && slot != null && nativePublicStore != null) {
            cached = inspectPublicSlotSummary(nativePublicStore, slot, name, author, version, cells);
            if (cached != null) {
                putSummaryCache(cacheKey, cached);
            }
        }

        String thumb = cached != null ? cached.thumbnailDataUrl : "";
        if (thumb.isEmpty()) {
            Path candidate = publicNativeDir != null ? publicNativeDir.resolve(id + PUBLIC_SUFFIX) : null;
            if (candidate != null) {
                thumb = readPairedPngDataUrl(candidate, libDir);
            }
        }

        Map<String, Object> card = new LinkedHashMap<String, Object>();
        card.put("id", id);
        card.put("name", (cached != null && !cached.name.isEmpty()) ? cached.name : name);
        card.put("author", (cached != null && !cached.author.isEmpty()) ? cached.author : author);
        card.put("ownerUuid", ownerUuid);
        card.put("uploadedBy", uploadedBy);
        card.put("version", (cached != null && !cached.version.isEmpty()) ? cached.version : version);
        card.put("gtnhVersion", cached != null ? cached.gtnhVersion : "");
        card.put("cells", Long.valueOf(cached != null && cached.cells > 0L ? cached.cells : cells));
        card.put("structures", Integer.valueOf(structures));
        card.put("elementCount", Integer.valueOf(cached != null ? cached.elementCount : 0));
        card.put("sizeX", Long.valueOf(cached != null ? cached.sizeX : 0L));
        card.put("sizeY", Long.valueOf(cached != null ? cached.sizeY : 0L));
        card.put("sizeZ", Long.valueOf(cached != null ? cached.sizeZ : 0L));
        card.put("layerCount", Integer.valueOf(cached != null ? cached.layerYs.size() : 0));
        card.put("bytes", Long.valueOf(bytes));
        card.put("revision", cached != null && !cached.revision.isEmpty() ? cached.revision : String.valueOf(revision));
        card.put("hash", hash);
        card.put("source", slot != null ? "public_native" : "server_library");
        card.put("thumbnailDataUrl", thumb);
        return card;
    }

    private void scanDiskDirectory(Path dir, Path libRoot, boolean publicSubdir,
        Map<String, Map<String, Object>> byId) {
        if (dir == null || !Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
            return;
        }
        DirectoryStream<Path> ds = null;
        try {
            ds = Files.newDirectoryStream(dir);
            for (Path p : ds) {
                if (byId.size() >= MAX_SCAN_FILES) break;
                if (p == null || Files.isSymbolicLink(p) || !Files.isRegularFile(p)) continue;
                String fileName = p.getFileName() != null ? p.getFileName().toString() : "";
                String lower = fileName.toLowerCase(Locale.ROOT);
                boolean isPub = lower.endsWith(PUBLIC_SUFFIX);
                boolean isNat = lower.endsWith(NATIVE_SUFFIX);
                if (!isPub && !isNat) continue;
                String id = stripBlueprintSuffix(fileName);
                if (id.isEmpty() || byId.containsKey(id)) continue;

                Map<String, Object> card = buildCardFromDiskFile(id, p, libRoot, isPub, publicSubdir);
                if (card != null) {
                    byId.put(id, card);
                }
            }
        } catch (IOException ignored) {
            // graceful skip
        } finally {
            closeQuietly(ds);
        }
    }

    private void scanPairStoreDirectory(Path dir, Map<String, Map<String, Object>> byId) {
        try {
            Object activeMap = mPairActive.invoke(null, dir);
            if (!(activeMap instanceof Map)) return;
            Map<?, ?> m = (Map<?, ?>) activeMap;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (byId.size() >= MAX_SCAN_FILES) break;
                String id = e.getKey() != null ? String.valueOf(e.getKey()) : "";
                if (id.isEmpty() || byId.containsKey(id)) continue;
                if (e.getValue() instanceof Path) {
                    Path p = (Path) e.getValue();
                    if (Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                        Map<String, Object> card = buildCardFromDiskFile(id, p, dir, false, false);
                        if (card != null) {
                            byId.put(id, card);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // pair store may not exist in this directory
        }
    }

    private Map<String, Object> buildCardFromDiskFile(String id, Path file, Path libRoot,
        boolean isPublicSuffix, boolean publicSubdir) {
        try {
            long fileBytes = Files.size(file);
            long mtime = Files.getLastModifiedTime(file).toMillis();
            String cacheKey = "disk|" + file.toAbsolutePath().toString() + "|" + fileBytes + "|" + mtime;
            CachedSummary cached = summaryCache.get(cacheKey);
            String uploader = "";
            String slotRevision = "";
            String slotDigest = "";
            int slotBytes = 0;
            int structures = 0;

            if (cached == null) {
                boolean directNative = mDefHasMagic != null && invokeBool(mDefHasMagic, null, false, file);
                if (directNative && mDefOpen != null) {
                    Object def = null;
                    try {
                        def = mDefOpen.invoke(null, file);
                        String pairedThumb = readPairedPngDataUrl(file, libRoot);
                        cached = extractSummaryFromNativeDef(def, id, pairedThumb);
                    } finally {
                        closeNativeDef(def);
                    }
                } else if (isPublicSuffix && cPublicStore != null && mPublicStoreLoad != null
                    && mPublicStoreDownload != null) {
                    Object store = cPublicStore.newInstance(file.getParent());
                    Object slot = mPublicStoreLoad.invoke(store, file);
                    if (slot != null) {
                        String sid = invokeStr(mSlotId, slot, "");
                        if (!sid.isEmpty()) {
                            id = sid;
                        }
                        uploader = invokeStr(mSlotUploader, slot, "");
                        long srev = invokeLong(mSlotRevision, slot, 0L);
                        slotRevision = srev > 0L ? String.valueOf(srev) : "";
                        slotDigest = invokeStr(mSlotDigest, slot, "");
                        slotBytes = invokeInt(mSlotBytes, slot, 0);
                        Object desc = invokeObj(mSlotLabel, slot);
                        String dName = desc != null ? invokeStr(mDescName, desc, id) : id;
                        String dAuthor = desc != null ? invokeStr(mDescAuthor, desc, "") : "";
                        String dVer = desc != null ? invokeStr(mDescVersion, desc, "") : "";
                        int dCells = desc != null ? invokeInt(mDescCells, desc, 0) : 0;
                        structures = desc != null ? invokeInt(mDescStructures, desc, 0) : 0;
                        cached = inspectPublicSlotSummary(store, slot, dName, dAuthor, dVer, dCells);
                    }
                }
                if (cached != null) {
                    putSummaryCache(cacheKey, cached);
                }
            }

            String thumb = cached != null ? cached.thumbnailDataUrl : readPairedPngDataUrl(file, libRoot);
            Map<String, Object> card = new LinkedHashMap<String, Object>();
            card.put("id", id);
            card.put("name", cached != null && !cached.name.isEmpty() ? cached.name : id);
            card.put("author", cached != null ? cached.author : "");
            card.put("uploadedBy", uploader);
            card.put("version", cached != null ? cached.version : "");
            card.put("gtnhVersion", cached != null ? cached.gtnhVersion : "");
            card.put("cells", Long.valueOf(cached != null ? cached.cells : 0L));
            card.put("structures", Integer.valueOf(structures));
            card.put("elementCount", Integer.valueOf(cached != null ? cached.elementCount : 0));
            card.put("sizeX", Long.valueOf(cached != null ? cached.sizeX : 0L));
            card.put("sizeY", Long.valueOf(cached != null ? cached.sizeY : 0L));
            card.put("sizeZ", Long.valueOf(cached != null ? cached.sizeZ : 0L));
            card.put("layerCount", Integer.valueOf(cached != null ? cached.layerYs.size() : 0));
            card.put("bytes", Long.valueOf(slotBytes > 0 ? slotBytes : fileBytes));
            card.put("revision", cached != null && !cached.revision.isEmpty() ? cached.revision : slotRevision);
            card.put("hash", slotDigest);
            card.put("source", publicSubdir || isPublicSuffix ? "public_native" : "local_native");
            card.put("fileName", file.getFileName() != null ? file.getFileName().toString() : "");
            card.put("lastModifiedMs", Long.valueOf(mtime));
            card.put("thumbnailDataUrl", thumb);
            return card;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[GridDeck/GTMB] Skipping unreadable blueprint file {}: {}", file, t.toString());
            }
            return null;
        }
    }

    private CachedSummary inspectPublicSlotSummary(Object store, Object slot,
        String fallbackName, String fallbackAuthor, String fallbackVersion, int fallbackCells) {
        if (mPublicStoreDownload == null || mArtifactDecode == null) {
            return new CachedSummary(0L, 0L, 0L, 0, fallbackCells, Collections.<Integer>emptyList(),
                "", fallbackName, fallbackAuthor, fallbackVersion, "", "");
        }
        Path tmp = null;
        Object def = null;
        try {
            byte[] raw = (byte[]) mPublicStoreDownload.invoke(store, slot);
            if (raw == null || raw.length == 0) {
                return null;
            }
            Object pair = mArtifactDecode.invoke(null, raw);
            if (pair == null) return null;
            String thumb = encodePngDataUrl((byte[]) invokeObj(mPairCover, pair));
            byte[] srcBytes = (byte[]) invokeObj(mPairSource, pair);
            if (srcBytes != null && srcBytes.length > 0 && mDefOpen != null) {
                tmp = Files.createTempFile("griddeck-gtmb-sum-", NATIVE_SUFFIX);
                Files.write(tmp, srcBytes);
                def = mDefOpen.invoke(null, tmp);
                if (def != null) {
                    return extractSummaryFromNativeDef(def, fallbackName, thumb);
                }
            }
            return new CachedSummary(0L, 0L, 0L, 0, fallbackCells, Collections.<Integer>emptyList(),
                "", fallbackName, fallbackAuthor, fallbackVersion, "", thumb);
        } catch (Throwable ignored) {
            return new CachedSummary(0L, 0L, 0L, 0, fallbackCells, Collections.<Integer>emptyList(),
                "", fallbackName, fallbackAuthor, fallbackVersion, "", "");
        } finally {
            closeNativeDef(def);
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private CachedSummary extractSummaryFromNativeDef(Object def, String fallbackName, String thumbDataUrl) {
        if (def == null) return null;
        Object frame = invokeObj(mDefFrame, def);
        long sx = frame != null ? longField(fFrameSizeX, frame, 0L) : 0L;
        long sy = frame != null ? longField(fFrameSizeY, frame, 0L) : 0L;
        long sz = frame != null ? longField(fFrameSizeZ, frame, 0L) : 0L;
        int elemCount = invokeInt(mDefElementCount, def, 0);
        long cells = invokeLong(mDefCells, def, 0L);
        List<Integer> layerYs = readLayerYs(def);
        String rev = invokeStr(mDefRevision, def, "");
        JsonObject meta = (JsonObject) invokeObj(mDefMetadata, def);
        String name = jsonStr(meta, "name", fallbackName);
        String author = jsonStr(meta, "authorName", "");
        String ver = jsonStr(meta, "gtmbVersion", "");
        String gtnhVer = jsonStr(meta, "gtnhVersion", "");
        return new CachedSummary(sx, sy, sz, elemCount, cells, layerYs, rev, name, author, ver, gtnhVer, thumbDataUrl);
    }

    private ResolvedSource resolveBlueprintSource(String id, Path libDir, Path publicNativeDir) {
        // Strict guard against path traversal, NUL bytes, Windows drive letters/alternate streams
        if (id == null || id.isEmpty()
            || id.indexOf('\0') >= 0
            || id.indexOf(':') >= 0
            || id.contains("..")
            || id.contains("/")
            || id.contains("\\")) {
            return null;
        }
        // 1. Live HologramServerLibrary published map (when available)
        Object liveLib = getLiveServerLibrary();
        if (liveLib != null && fLibPublished != null) {
            Object rawMap = getField(fLibPublished, liveLib);
            Object nativePublicStore = getField(fLibNativePublic, liveLib);
            if (rawMap instanceof Map) {
                Object entry = ((Map<?, ?>) rawMap).get(id);
                if (entry != null) {
                    Object slot = getField(fEntryNativeSlot, entry);
                    Path pubFile = resolveContainedFile(publicNativeDir, id + PUBLIC_SUFFIX);
                    if (slot != null && nativePublicStore != null) {
                        return new ResolvedSource(id, pubFile, entry, slot, nativePublicStore, true);
                    }
                    if (pubFile != null && Files.isRegularFile(pubFile) && !Files.isSymbolicLink(pubFile)) {
                        boolean isRawNative = mDefHasMagic != null && invokeBool(mDefHasMagic, null, false, pubFile);
                        return new ResolvedSource(id, pubFile, entry, slot, nativePublicStore, !isRawNative);
                    }
                }
            }
        }

        // 2. Direct disk lookup under .gtmb-public-native-v2/ with strict Path.startsWith(baseDir) containment
        if (publicNativeDir != null && Files.isDirectory(publicNativeDir)) {
            Path p = resolveContainedFile(publicNativeDir, id + PUBLIC_SUFFIX);
            if (p != null && Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                boolean isRawNative = mDefHasMagic != null && invokeBool(mDefHasMagic, null, false, p);
                return new ResolvedSource(id, p, null, null, null, !isRawNative);
            }
            Path p2 = resolveContainedFile(publicNativeDir, id + NATIVE_SUFFIX);
            if (p2 != null && Files.isRegularFile(p2) && !Files.isSymbolicLink(p2)) {
                return new ResolvedSource(id, p2, null, null, null, false);
            }
        }

        // 3. Direct disk lookup under MiaoBlueprints/ with strict Path.startsWith(baseDir) containment
        if (libDir != null && Files.isDirectory(libDir)) {
            Path p = resolveContainedFile(libDir, id + PUBLIC_SUFFIX);
            if (p != null && Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                boolean isRawNative = mDefHasMagic != null && invokeBool(mDefHasMagic, null, false, p);
                return new ResolvedSource(id, p, null, null, null, !isRawNative);
            }
            Path p2 = resolveContainedFile(libDir, id + NATIVE_SUFFIX);
            if (p2 != null && Files.isRegularFile(p2) && !Files.isSymbolicLink(p2)) {
                return new ResolvedSource(id, p2, null, null, null, false);
            }
        }

        // 4. NativeBlueprintPairStore lookup (must remain strictly contained within libDir)
        if (libDir != null && mPairActive != null) {
            try {
                Path normBase = libDir.toAbsolutePath().normalize();
                Object activeMap = mPairActive.invoke(null, libDir);
                if (activeMap instanceof Map) {
                    Object val = ((Map<?, ?>) activeMap).get(id);
                    if (val instanceof Path) {
                        Path candidate = ((Path) val).toAbsolutePath().normalize();
                        if (candidate.startsWith(normBase)
                            && Files.isRegularFile(candidate)
                            && !Files.isSymbolicLink(candidate)) {
                            return new ResolvedSource(id, candidate, null, null, null, false);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return null;
    }

    private static Path resolveContainedFile(Path baseDir, String fileName) {
        if (baseDir == null || fileName == null || fileName.isEmpty()) {
            return null;
        }
        try {
            Path normBase = baseDir.toAbsolutePath().normalize();
            Path resolved = normBase.resolve(fileName).normalize();
            if (!resolved.startsWith(normBase)) {
                return null;
            }
            return resolved;
        } catch (Exception ignored) {
            return null;
        }
    }

    private byte[] downloadPublicWrapperBytes(ResolvedSource src) throws Exception {
        if (src.nativePublicStore != null && src.nativeSlot != null && mPublicStoreDownload != null) {
            return (byte[]) mPublicStoreDownload.invoke(src.nativePublicStore, src.nativeSlot);
        }
        if (src.filePath != null && Files.isRegularFile(src.filePath)
            && cPublicStore != null && mPublicStoreLoad != null && mPublicStoreDownload != null) {
            Object store = cPublicStore.newInstance(src.filePath.getParent());
            Object slot = mPublicStoreLoad.invoke(store, src.filePath);
            if (slot != null) {
                return (byte[]) mPublicStoreDownload.invoke(store, slot);
            }
        }
        return null;
    }

    // ---- Internal Helpers: NativeBlueprintDefinition BOM & Voxel Sampling ----

    private ElementMeta[] readElementDictionary(Object def, int elementCount) {
        int safeCount = Math.max(0, Math.min(elementCount, 65536));
        ElementMeta[] out = new ElementMeta[safeCount];
        for (int i = 0; i < safeCount; i++) {
            JsonObject el = null;
            try {
                el = (JsonObject) mDefElement.invoke(def, Integer.valueOf(i));
            } catch (Throwable ignored) {
                // ignore
            }
            out[i] = parseElementMeta(i, el);
        }
        return out;
    }

    private ElementMeta parseElementMeta(int index, JsonObject el) {
        if (el == null) {
            return new ElementMeta(index, "", "", 0, 1, "", "", "Unknown #" + index, "", "#64748b", true);
        }
        boolean excluded = jsonBool(el, "excluded", false);
        boolean controller = jsonBool(el, "controller", false);
        String blockId = jsonStr(el, "block", "");
        String itemId = jsonStr(el, "item", "");
        if (itemId.isEmpty()) {
            itemId = jsonStr(el, "defaultItem", "");
        }
        if (itemId.isEmpty()) {
            itemId = blockId;
        }
        int meta = jsonInt(el, "damage", jsonInt(el, "defaultDamage", jsonInt(el, "metadata", 0)));
        if (meta < 0) meta = 0;
        int countPerCell = Math.max(1, jsonInt(el, "count", 1));
        String role = jsonStr(el, "structureRole", controller ? "controller" : "");
        String prompt = jsonStr(el, "prompt", "");

        if ("minecraft:air".equalsIgnoreCase(blockId) || "minecraft:air".equalsIgnoreCase(itemId)) {
            excluded = true;
        }

        String itemKey = itemId.isEmpty() ? "" : ("item:" + itemId + "@" + meta);
        String displayName = resolveLocalizedName(itemId, blockId, meta, prompt);
        String colorHex = computeVoxelColor(itemId, blockId, role, controller);
        return new ElementMeta(index, blockId, itemId, meta, countPerCell, itemKey, itemKey,
            displayName, role, colorHex, excluded);
    }

    private String resolveLocalizedName(String itemId, String blockId, int meta, String prompt) {
        // Off-main-thread safe: check cached AssetRegistry only (never construct ItemStack off main thread!)
        String itemKey = !itemId.isEmpty() ? ("item:" + itemId + "@" + meta) : "";
        if (assets != null && !itemKey.isEmpty()) {
            try {
                String cached = assets.getLocalizedName(itemKey);
                if (cached != null && !cached.trim().isEmpty()) {
                    return cached.trim();
                }
                assets.requestLocalizedName(itemKey, "item", itemId, meta);
            } catch (Throwable ignored) {}
        }
        if (prompt != null && !prompt.isEmpty()) {
            return prompt;
        }
        String raw = !itemId.isEmpty() ? itemId : blockId;
        if (raw.isEmpty()) return "Unknown Block";
        return meta > 0 ? (raw + "@" + meta) : raw;
    }

    @Override
    public Map<String, String> resolveLocalizedNamesOnMainThread(List<Map<String, Object>> bomRows) {
        Map<String, String> resolved = new LinkedHashMap<String, String>();
        if (bomRows == null || bomRows.isEmpty()) {
            return resolved;
        }
        for (int i = 0; i < bomRows.size(); i++) {
            Map<String, Object> row = bomRows.get(i);
            if (row == null) continue;
            String itemKey = strVal(row.get("itemKey"));
            String blockId = strVal(row.get("blockId"));
            int meta = row.get("meta") instanceof Number ? ((Number) row.get("meta")).intValue() : 0;
            String itemId = "";
            if (itemKey.startsWith("item:")) {
                int at = itemKey.lastIndexOf('@');
                itemId = at > 5 ? itemKey.substring(5, at) : itemKey.substring(5);
            }
            if (itemKey.isEmpty() && blockId.isEmpty()) continue;
            if (assets != null && !itemKey.isEmpty()) {
                String cached = assets.getLocalizedName(itemKey);
                if (cached != null && !cached.trim().isEmpty()) {
                    resolved.put(itemKey, cached.trim());
                    continue;
                }
            }
            String dn = resolveItemStackNameMainThread(itemId, blockId, meta);
            if (dn != null && !dn.isEmpty() && !itemKey.isEmpty()) {
                resolved.put(itemKey, dn);
            }
        }
        return resolved;
    }

    private static String resolveItemStackNameMainThread(String itemId, String blockId, int meta) {
        try {
            if (!itemId.isEmpty() && Item.itemRegistry != null) {
                Object obj = Item.itemRegistry.getObject(itemId);
                if (obj instanceof Item) {
                    ItemStack stack = new ItemStack((Item) obj, 1, meta);
                    String dn = stack.getDisplayName();
                    if (dn != null && !dn.trim().isEmpty()) {
                        return dn.trim();
                    }
                }
            }
            if (!blockId.isEmpty() && Block.blockRegistry != null) {
                Object obj = Block.blockRegistry.getObject(blockId);
                if (obj instanceof Block) {
                    ItemStack stack = new ItemStack((Block) obj, 1, meta);
                    if (stack.getItem() != null) {
                        String dn = stack.getDisplayName();
                        if (dn != null && !dn.trim().isEmpty()) {
                            return dn.trim();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private List<Map<String, Object>> buildBom(Object def, ElementMeta[] elements, List<Integer> layerYs) {
        long[] countsByElement = new long[elements.length];
        boolean counted = false;

        // Fast path: NativeBlueprintSpatialView.counts() -> Map<Long descriptor, Integer count>
        if (mDefSpatial != null && mSpatialCounts != null && mSpatialElement != null) {
            try {
                Object spatial = mDefSpatial.invoke(def);
                Object rawCounts = spatial != null ? mSpatialCounts.invoke(spatial) : null;
                if (rawCounts instanceof Map) {
                    Map<?, ?> hist = (Map<?, ?>) rawCounts;
                    for (Map.Entry<?, ?> e : hist.entrySet()) {
                        if (!(e.getKey() instanceof Number) || !(e.getValue() instanceof Number)) continue;
                        long desc = ((Number) e.getKey()).longValue();
                        long cnt = ((Number) e.getValue()).longValue();
                        int elIdx = invokeInt(mSpatialElement, null, -1, Long.valueOf(desc));
                        if (elIdx >= 0 && elIdx < countsByElement.length && cnt > 0L) {
                            countsByElement[elIdx] += cnt;
                        }
                    }
                    counted = true;
                }
            } catch (Throwable ignored) {
                counted = false;
            }
        }

        // Fallback path: scan layerCursor runs
        if (!counted && mDefLayerCursor != null && mCursorNext != null) {
            int maxLayers = Math.min(layerYs.size(), 512);
            for (int li = 0; li < maxLayers; li++) {
                Object cursor = null;
                try {
                    cursor = mDefLayerCursor.invoke(def, layerYs.get(li));
                    int safety = 0;
                    while (cursor != null && invokeBool(mCursorNext, cursor, false) && safety++ < 250000) {
                        int elIdx = invokeInt(mCursorElement, cursor, -1);
                        int len = invokeInt(mCursorLength, cursor, 0);
                        if (elIdx >= 0 && elIdx < countsByElement.length && len > 0) {
                            countsByElement[elIdx] += len;
                        }
                    }
                } catch (Throwable ignored) {
                    // skip failed layer
                } finally {
                    closeCursor(cursor);
                }
            }
        }

        // Aggregate by canonical itemKey
        Map<String, Map<String, Object>> agg = new LinkedHashMap<String, Map<String, Object>>();
        for (int i = 0; i < elements.length; i++) {
            ElementMeta em = elements[i];
            long cells = countsByElement[i];
            if (em == null || em.excluded || cells <= 0L) continue;
            long req = cells * em.countPerCell;
            String aggKey = !em.itemKey.isEmpty() ? em.itemKey : ("elem:" + i);
            Map<String, Object> row = agg.get(aggKey);
            if (row == null) {
                row = new LinkedHashMap<String, Object>();
                row.put("name", em.label);
                row.put("itemKey", em.itemKey);
                row.put("iconKey", em.iconKey);
                row.put("blockId", em.blockId);
                row.put("meta", Integer.valueOf(em.meta));
                row.put("role", em.role);
                row.put("colorHex", em.colorHex);
                row.put("required", Long.valueOf(req));
                row.put("stock", Long.valueOf(-1L));
                row.put("shortage", Long.valueOf(-1L));
                row.put("craftable", Boolean.FALSE);
                agg.put(aggKey, row);
            } else {
                long prev = longVal(row.get("required"), 0L);
                row.put("required", Long.valueOf(prev + req));
            }
        }

        List<Map<String, Object>> bom = new ArrayList<Map<String, Object>>(agg.values());
        Collections.sort(bom, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                long ra = longVal(a.get("required"), 0L);
                long rb = longVal(b.get("required"), 0L);
                int c = Long.compare(rb, ra);
                if (c != 0) return c;
                return strVal(a.get("name")).compareToIgnoreCase(strVal(b.get("name")));
            }
        });
        return bom;
    }

    private static final class VoxelSampleResult {
        final List<Map<String, Object>> voxels;
        final long totalInScope;
        final boolean sampled;

        VoxelSampleResult(List<Map<String, Object>> voxels, long totalInScope, boolean sampled) {
            this.voxels = voxels;
            this.totalInScope = totalInScope;
            this.sampled = sampled;
        }
    }

    private VoxelSampleResult sampleVoxels(Object def, ElementMeta[] elements, List<Integer> layerYs,
        Integer selectedLayerY, long totalBlueprintCells) {
        List<Map<String, Object>> voxels = new ArrayList<Map<String, Object>>();
        if (mDefLayerCursor == null || mCursorNext == null || layerYs.isEmpty()) {
            return new VoxelSampleResult(voxels, 0L, false);
        }

        List<Integer> targetLayers;
        long estimatedInScope;
        if (selectedLayerY != null) {
            targetLayers = Collections.singletonList(selectedLayerY);
            estimatedInScope = countLayerCells(def, selectedLayerY.intValue());
        } else {
            targetLayers = layerYs;
            estimatedInScope = totalBlueprintCells > 0L ? totalBlueprintCells : 0L;
        }

        int stride = 1;
        if (estimatedInScope > MAX_PREVIEW_VOXELS) {
            stride = (int) Math.max(1L, (estimatedInScope + MAX_PREVIEW_VOXELS - 1L) / MAX_PREVIEW_VOXELS);
        }

        long seenCells = 0L;
        boolean sampled = stride > 1;
        for (int li = 0; li < targetLayers.size(); li++) {
            int y = targetLayers.get(li).intValue();
            Object cursor = null;
            try {
                cursor = mDefLayerCursor.invoke(def, Integer.valueOf(y));
                int runSafety = 0;
                while (cursor != null && invokeBool(mCursorNext, cursor, false) && runSafety++ < 250000) {
                    int elIdx = invokeInt(mCursorElement, cursor, -1);
                    int len = invokeInt(mCursorLength, cursor, 0);
                    long start = invokeLong(mCursorStart, cursor, 0L);
                    if (elIdx < 0 || elIdx >= elements.length || len <= 0) continue;
                    ElementMeta em = elements[elIdx];
                    if (em == null || em.excluded) continue;

                    long offset = 0L;
                    if (stride > 1) {
                        long rem = seenCells % stride;
                        offset = rem == 0L ? 0L : (stride - rem);
                    }
                    for (long k = offset; k < len; k += stride) {
                        if (voxels.size() >= MAX_PREVIEW_VOXELS) {
                            sampled = true;
                            break;
                        }
                        long pos = start + k;
                        int vx = invokeInt(mCursorX, cursor, 0, Long.valueOf(pos));
                        int vz = invokeInt(mCursorZ, cursor, 0, Long.valueOf(pos));
                        Map<String, Object> pt = new LinkedHashMap<String, Object>();
                        pt.put("x", Integer.valueOf(vx));
                        pt.put("y", Integer.valueOf(y));
                        pt.put("z", Integer.valueOf(vz));
                        pt.put("colorHex", em.colorHex);
                        pt.put("label", em.label);
                        voxels.add(pt);
                    }
                    seenCells += len;
                }
            } catch (Throwable ignored) {
                // skip unreadable layer
            } finally {
                closeCursor(cursor);
            }
        }

        long totalInScope = selectedLayerY != null ? seenCells : Math.max(estimatedInScope, seenCells);
        return new VoxelSampleResult(voxels, totalInScope, sampled || voxels.size() < totalInScope);
    }

    private long countLayerCells(Object def, int layerY) {
        long count = 0L;
        Object cursor = null;
        try {
            cursor = mDefLayerCursor.invoke(def, Integer.valueOf(layerY));
            int safety = 0;
            while (cursor != null && invokeBool(mCursorNext, cursor, false) && safety++ < 250000) {
                int len = invokeInt(mCursorLength, cursor, 0);
                if (len > 0) count += len;
            }
        } catch (Throwable ignored) {
            return 0L;
        } finally {
            closeCursor(cursor);
        }
        return count;
    }

    // ---- Internal Helpers: Jobs & Metrics ----

    private List<Map<String, Object>> readPlacementJobs() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (fWorkspaceSessions == null) return out;
        Object raw = getField(fWorkspaceSessions, null);
        if (!(raw instanceof Map)) return out;

        Map<?, ?> sessions = (Map<?, ?>) raw;
        for (Map.Entry<?, ?> e : sessions.entrySet()) {
            Object sess = e.getValue();
            if (sess == null) continue;
            int jobId = intField(fSessJob, sess, 0);
            boolean isOpen = boolField(fSessOpen, sess, false);
            String progressPhase = strVal(getField(fSessProgressPhase, sess));
            String phase = strVal(getField(fSessPhase, sess));
            if (jobId <= 0 && !isOpen && progressPhase.isEmpty()) continue;

            Object playerObj = getField(fSessPlayer, sess);
            String playerName = extractPlayerName(playerObj);
            String uuidStr = e.getKey() != null ? String.valueOf(e.getKey()) : "";

            int completed = intField(fSessCompleted, sess, 0);
            int cursor = intField(fSessCursor, sess, 0);
            int total = 0;
            Object planStatus = getField(fSessPlanStatus, sess);
            if (planStatus instanceof Collection) {
                total = ((Collection<?>) planStatus).size();
            }
            if (total == 0) {
                Object exp = getField(fSessExpectedBlocks, sess);
                if (exp instanceof Collection) {
                    total = ((Collection<?>) exp).size();
                }
            }
            if (total < completed) total = completed;

            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("player", playerName);
            row.put("playerUuid", uuidStr);
            row.put("sessionId", strVal(getField(fSessId, sess)));
            row.put("jobId", Integer.valueOf(jobId));
            row.put("active", Boolean.valueOf(jobId > 0));
            row.put("open", Boolean.valueOf(isOpen));
            row.put("dim", Integer.valueOf(intField(fSessDim, sess, 0)));
            row.put("x", Integer.valueOf(intField(fSessX, sess, 0)));
            row.put("y", Integer.valueOf(intField(fSessY, sess, 0)));
            row.put("z", Integer.valueOf(intField(fSessZ, sess, 0)));
            row.put("phase", !progressPhase.isEmpty() ? progressPhase : phase);
            row.put("completed", Integer.valueOf(completed));
            row.put("cursor", Integer.valueOf(cursor));
            row.put("total", Integer.valueOf(total));
            row.put("progressPct", Double.valueOf(total > 0 ? Math.min(100.0D, (completed * 100.0D) / total) : 0.0D));
            row.put("missingCells", Integer.valueOf(intField(fSessMissing, sess, 0)));
            row.put("protectedCells", Integer.valueOf(intField(fSessProtected, sess, 0)));
            row.put("unsupportedCells", Integer.valueOf(intField(fSessUnsupported, sess, 0)));
            row.put("skippedCells", Integer.valueOf(intField(fSessSkipped, sess, 0)));
            row.put("resourceMissing", strVal(getField(fSessResourceMissing, sess)));
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> readDemolitionJobs() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (fDemolitionJobs == null) return out;
        Object raw = getField(fDemolitionJobs, null);
        if (!(raw instanceof Map)) return out;

        Map<?, ?> jobs = (Map<?, ?>) raw;
        for (Map.Entry<?, ?> e : jobs.entrySet()) {
            Object job = e.getValue();
            if (job == null) continue;
            Object playerObj = getField(fDemoPlayer, job);
            Object cursorObj = getField(fDemoCursor, job);
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("player", extractPlayerName(playerObj));
            row.put("playerUuid", e.getKey() != null ? String.valueOf(e.getKey()) : "");
            row.put("dim", Integer.valueOf(intField(fDemoDim, job, 0)));
            row.put("removed", Long.valueOf(longField(fDemoRemoved, job, 0L)));
            row.put("protectedCount", Long.valueOf(longField(fDemoProtected, job, 0L)));
            row.put("x", Integer.valueOf(cursorObj != null ? intField(fDemoCursorX, cursorObj, 0) : 0));
            row.put("y", Integer.valueOf(cursorObj != null ? intField(fDemoCursorY, cursorObj, 0) : 0));
            row.put("z", Integer.valueOf(cursorObj != null ? intField(fDemoCursorZ, cursorObj, 0) : 0));
            row.put("done", Boolean.valueOf(cursorObj != null && invokeBool(mDemoCursorDone, cursorObj, false)));
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> readAeCraftingOrders() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (fAeOrdersMap == null) return out;
        Object raw = getField(fAeOrdersMap, null);
        if (!(raw instanceof Map)) return out;

        Map<?, ?> orders = (Map<?, ?>) raw;
        for (Map.Entry<?, ?> e : orders.entrySet()) {
            Object order = e.getValue();
            if (order == null) continue;
            Object playerObj = getField(fOrderPlayer, order);
            long total = longField(fOrderTotal, order, 0L);
            long done = longField(fOrderDone, order, 0L);
            List<String> reqLabels = new ArrayList<String>();
            int reqCount = 0;
            Object reqsObj = getField(fOrderRequests, order);
            if (reqsObj instanceof List) {
                List<?> reqList = (List<?>) reqsObj;
                reqCount = reqList.size();
                int cap = Math.min(reqCount, 12);
                for (int i = 0; i < cap; i++) {
                    Object r = reqList.get(i);
                    String lbl = r != null ? strVal(getField(fRequestLabel, r)) : "";
                    if (!lbl.isEmpty()) reqLabels.add(lbl);
                }
            }

            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("id", strVal(getField(fOrderId, order)));
            row.put("player", extractPlayerName(playerObj));
            row.put("playerUuid", e.getKey() != null ? String.valueOf(e.getKey()) : "");
            row.put("session", strVal(getField(fOrderSession, order)));
            row.put("active", Boolean.valueOf(boolField(fOrderActive, order, false)));
            row.put("state", strVal(getField(fOrderState, order)));
            row.put("status", strVal(getField(fOrderStatus, order)));
            row.put("total", Long.valueOf(total));
            row.put("done", Long.valueOf(done));
            row.put("received", Long.valueOf(longField(fOrderReceived, order, 0L)));
            row.put("waiting", Long.valueOf(longField(fOrderWaiting, order, 0L)));
            row.put("index", Integer.valueOf(intField(fOrderIndex, order, 0)));
            row.put("progressPct", Double.valueOf(total > 0L ? Math.min(100.0D, (done * 100.0D) / total) : 0.0D));
            row.put("uncertainDelivery", Boolean.valueOf(boolField(fOrderUncertain, order, false)));
            row.put("requestCount", Integer.valueOf(reqCount));
            row.put("requestLabels", reqLabels);
            out.add(row);
        }
        return out;
    }

    private Map<String, Object> readRuntimeMetrics() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        boolean enabled = mMetricsIsEnabled != null && invokeBool(mMetricsIsEnabled, null, false);
        out.put("enabled", Boolean.valueOf(enabled));
        if (mMetricsSnapshot != null) {
            Object snap = invokeObj(mMetricsSnapshot, null);
            if (snap instanceof NBTTagCompound) {
                out.put("snapshot", nbtCompoundToMap((NBTTagCompound) snap, 0));
            }
        }
        return out;
    }

    // ---- Internal Helpers: Recovery NBT Parsing ----

    private NBTTagCompound readCompressedNbtSafe(Path file, long size) {
        if (size <= 0L || size > MAX_RECOVERY_FILE_BYTES) {
            return null;
        }
        InputStream in = null;
        try {
            in = new BufferedInputStream(new FileInputStream(file.toFile()));
            return CompressedStreamTools.readCompressed(in);
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private Map<String, Object> parseRecoveryTag(NBTTagCompound tag, String source, String fallbackPlayer,
        String fallbackUuid, String fileName, long fileSize, long lastModifiedMs) {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("source", source);
        row.put("fileName", fileName);
        row.put("fileSizeBytes", Long.valueOf(fileSize));
        row.put("lastModifiedMs", Long.valueOf(lastModifiedMs));
        if (tag == null) {
            row.put("player", fallbackPlayer);
            row.put("playerUuid", fallbackUuid);
            row.put("id", stripExtension(fileName));
            row.put("revision", Long.valueOf(0L));
            row.put("phase", "unreadable");
            row.put("settled", Boolean.FALSE);
            row.put("scopeUncertainReason", "");
            row.put("failure", "Unable to decode compressed NBT");
            row.put("dim", Integer.valueOf(0));
            row.put("x", Integer.valueOf(0));
            row.put("y", Integer.valueOf(0));
            row.put("z", Integer.valueOf(0));
            row.put("itemCount", Integer.valueOf(0));
            return row;
        }
        String playerUuid = tag.hasKey("player") ? tag.getString("player") : fallbackUuid;
        String playerName = !fallbackPlayer.isEmpty() ? fallbackPlayer : playerUuid;
        String id = tag.hasKey("id") ? tag.getString("id") : stripExtension(fileName);
        long rev = tag.hasKey("revision") ? tag.getLong("revision") : 0L;
        String phase = tag.hasKey("phase") ? tag.getString("phase") : "pending";
        boolean settled = tag.getBoolean("settled");
        String uncertain = tag.hasKey("scopeUncertainReason") ? tag.getString("scopeUncertainReason") : "";
        String failure = tag.hasKey("failure") ? tag.getString("failure") : "";
        int dim = tag.hasKey("dimension") ? tag.getInteger("dimension") : tag.getInteger("dim");
        int x = tag.getInteger("x");
        int y = tag.getInteger("y");
        int z = tag.getInteger("z");
        int itemCount = 0;
        if (tag.hasKey("inventory")) {
            NBTTagList inv = tag.getTagList("inventory", 10);
            itemCount = inv != null ? inv.tagCount() : 0;
        } else if (tag.hasKey("items")) {
            NBTTagList inv = tag.getTagList("items", 10);
            itemCount = inv != null ? inv.tagCount() : 0;
        }

        row.put("player", playerName);
        row.put("playerUuid", playerUuid);
        row.put("id", id);
        row.put("revision", Long.valueOf(rev));
        row.put("phase", phase);
        row.put("settled", Boolean.valueOf(settled));
        row.put("scopeUncertainReason", uncertain);
        row.put("failure", failure);
        row.put("dim", Integer.valueOf(dim));
        row.put("x", Integer.valueOf(x));
        row.put("y", Integer.valueOf(y));
        row.put("z", Integer.valueOf(z));
        row.put("itemCount", Integer.valueOf(itemCount));
        return row;
    }

    // ---- Internal Helpers: PNG Thumbnails, Frame, NBT & JSON Conversion ----

    private String readPairedPngDataUrl(Path blueprintPath, Path libRoot) {
        if (blueprintPath == null) return "";
        String fileName = blueprintPath.getFileName() != null ? blueprintPath.getFileName().toString() : "";
        String stem = stripBlueprintSuffix(fileName);
        List<Path> candidates = new ArrayList<Path>(4);
        Path parent = blueprintPath.getParent();
        if (parent != null) {
            candidates.add(parent.resolve(fileName + ".png"));
            if (!stem.isEmpty()) {
                candidates.add(parent.resolve(stem + ".png"));
            }
        }
        if (libRoot != null && !stem.isEmpty()) {
            candidates.add(libRoot.resolve(stem + ".png"));
        }
        for (int i = 0; i < candidates.size(); i++) {
            Path p = candidates.get(i);
            try {
                if (Files.isRegularFile(p) && !Files.isSymbolicLink(p)) {
                    long sz = Files.size(p);
                    if (sz > 8L && sz <= MAX_THUMBNAIL_BYTES) {
                        byte[] data = Files.readAllBytes(p);
                        String url = encodePngDataUrl(data);
                        if (!url.isEmpty()) return url;
                    }
                }
            } catch (IOException ignored) {
                // ignore unreadable candidate
            }
        }
        return "";
    }

    static String encodePngDataUrl(byte[] bytes) {
        if (bytes == null || bytes.length < 8 || bytes.length > MAX_THUMBNAIL_BYTES) {
            return "";
        }
        // Verify PNG magic signature: 89 50 4E 47 0D 0A 1A 0A
        if ((bytes[0] & 0xFF) != 0x89 || (bytes[1] & 0xFF) != 0x50
            || (bytes[2] & 0xFF) != 0x4E || (bytes[3] & 0xFF) != 0x47) {
            return "";
        }
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private Map<String, Object> readFrameMap(Object frame) {
        if (frame == null) return emptyFrameMap();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("minX", Integer.valueOf(intField(fFrameMinX, frame, 0)));
        m.put("minY", Integer.valueOf(intField(fFrameMinY, frame, 0)));
        m.put("minZ", Integer.valueOf(intField(fFrameMinZ, frame, 0)));
        m.put("anchorX", Integer.valueOf(intField(fFrameAnchorX, frame, 0)));
        m.put("anchorY", Integer.valueOf(intField(fFrameAnchorY, frame, 0)));
        m.put("anchorZ", Integer.valueOf(intField(fFrameAnchorZ, frame, 0)));
        m.put("sizeX", Long.valueOf(longField(fFrameSizeX, frame, 0L)));
        m.put("sizeY", Long.valueOf(longField(fFrameSizeY, frame, 0L)));
        m.put("sizeZ", Long.valueOf(longField(fFrameSizeZ, frame, 0L)));
        return m;
    }

    private static Map<String, Object> emptyFrameMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("minX", Integer.valueOf(0));
        m.put("minY", Integer.valueOf(0));
        m.put("minZ", Integer.valueOf(0));
        m.put("anchorX", Integer.valueOf(0));
        m.put("anchorY", Integer.valueOf(0));
        m.put("anchorZ", Integer.valueOf(0));
        m.put("sizeX", Long.valueOf(0L));
        m.put("sizeY", Long.valueOf(0L));
        m.put("sizeZ", Long.valueOf(0L));
        return m;
    }

    private Map<String, Object> buildFallbackMetadata(ResolvedSource src) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", src.id);
        if (src.liveEntry != null) {
            m.put("name", invokeStr(mEntryName, src.liveEntry, src.id));
            m.put("authorName", invokeStr(mEntryAuthor, src.liveEntry, ""));
            m.put("uploadedBy", strVal(getField(fEntryUploadedBy, src.liveEntry)));
            m.put("gtmbVersion", invokeStr(mEntryVersion, src.liveEntry, ""));
        } else {
            m.put("name", src.id);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private List<Integer> readLayerYs(Object def) {
        Object raw = invokeObj(mDefLayerYs, def);
        if (!(raw instanceof List)) return Collections.emptyList();
        List<?> list = (List<?>) raw;
        List<Integer> out = new ArrayList<Integer>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item instanceof Number) {
                out.add(Integer.valueOf(((Number) item).intValue()));
            }
        }
        Collections.sort(out);
        return out;
    }

    private Map<String, Object> nbtCompoundToMap(NBTTagCompound tag, int depth) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (tag == null || depth > 4 || mNbtKeySet == null) return out;
        Object rawKeys = invokeObj(mNbtKeySet, tag);
        if (!(rawKeys instanceof Set)) return out;
        int count = 0;
        for (Object kObj : (Set<?>) rawKeys) {
            if (count++ >= 128) break;
            if (kObj == null) continue;
            String k = String.valueOf(kObj);
            NBTBase base = tag.getTag(k);
            if (base == null) continue;
            byte id = base.getId();
            if (id == 1) {
                out.put(k, Byte.valueOf(tag.getByte(k)));
            } else if (id == 2) {
                out.put(k, Short.valueOf(tag.getShort(k)));
            } else if (id == 3) {
                out.put(k, Integer.valueOf(tag.getInteger(k)));
            } else if (id == 4) {
                out.put(k, Long.valueOf(tag.getLong(k)));
            } else if (id == 5) {
                out.put(k, Float.valueOf(tag.getFloat(k)));
            } else if (id == 6) {
                out.put(k, Double.valueOf(tag.getDouble(k)));
            } else if (id == 8) {
                out.put(k, tag.getString(k));
            } else if (id == 10) {
                out.put(k, nbtCompoundToMap(tag.getCompoundTag(k), depth + 1));
            } else if (id == 9) {
                NBTTagList list = tag.getTagList(k, 10);
                out.put(k, Integer.valueOf(list != null ? list.tagCount() : 0));
            }
        }
        return out;
    }

    private static Map<String, Object> jsonObjectToMap(JsonObject obj) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (obj == null) return out;
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
            out.put(e.getKey(), jsonToJava(e.getValue(), 0));
        }
        return out;
    }

    private static Object jsonToJava(JsonElement el, int depth) {
        if (el == null || el.isJsonNull() || depth > 5) return null;
        if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return Boolean.valueOf(p.getAsBoolean());
            if (p.isNumber()) {
                double d = p.getAsDouble();
                long l = p.getAsLong();
                if (d == (double) l) return Long.valueOf(l);
                return Double.valueOf(d);
            }
            return p.getAsString();
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            int cap = Math.min(arr.size(), 64);
            List<Object> list = new ArrayList<Object>(cap);
            for (int i = 0; i < cap; i++) {
                list.add(jsonToJava(arr.get(i), depth + 1));
            }
            return list;
        }
        if (el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            int count = 0;
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                if (count++ >= 64) break;
                map.put(e.getKey(), jsonToJava(e.getValue(), depth + 1));
            }
            return map;
        }
        return null;
    }

    private static String computeVoxelColor(String itemId, String blockId, String role, boolean controller) {
        String key = (itemId + " " + blockId + " " + role).toLowerCase(Locale.ROOT);
        if (controller || key.contains("controller")) return "#f59e0b";
        if (key.contains("hatch") || key.contains("bus") || key.contains("dynamo") || key.contains("energy")) {
            return "#38bdf8";
        }
        if (key.contains("glass") || key.contains("window")) return "#7dd3fc";
        if (key.contains("coil") || key.contains("heating")) return "#fb7185";
        if (key.contains("pipe") || key.contains("cable") || key.contains("wire")) return "#fb923c";
        if (key.contains("appliedenergistics") || key.contains("me_")) return "#a78bfa";
        if (key.contains("casing") || key.contains("frame")) return "#94a3b8";
        // Deterministic muted industrial palette derived from block name hash
        String[] palette = new String[] {
            "#60a5fa", "#34d399", "#fbbf24", "#c084fc", "#2dd4bf", "#f472b6", "#a3e635", "#818cf8"
        };
        int h = Math.abs(key.hashCode());
        return palette[h % palette.length];
    }

    private static boolean matchesQuery(Map<String, Object> card, String q) {
        return containsLower(card.get("id"), q)
            || containsLower(card.get("name"), q)
            || containsLower(card.get("author"), q)
            || containsLower(card.get("uploadedBy"), q)
            || containsLower(card.get("version"), q);
    }

    private static boolean containsLower(Object v, String q) {
        if (v == null) return false;
        return String.valueOf(v).toLowerCase(Locale.ROOT).contains(q);
    }

    private void putSummaryCache(String key, CachedSummary val) {
        summaryCache.put(key, val);
    }

    private void closeNativeDef(Object def) {
        if (def == null) return;
        try {
            if (def instanceof Closeable) {
                ((Closeable) def).close();
            } else if (mDefClose != null) {
                mDefClose.invoke(def);
            }
        } catch (Throwable ignored) {
            // ignore close errors
        }
    }

    private void closeCursor(Object cursor) {
        if (cursor == null) return;
        try {
            if (cursor instanceof Closeable) {
                ((Closeable) cursor).close();
            } else if (mCursorClose != null) {
                mCursorClose.invoke(cursor);
            }
        } catch (Throwable ignored) {
            // ignore close errors
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // ignore
        }
    }

    private static String extractPlayerName(Object playerObj) {
        if (playerObj instanceof EntityPlayer) {
            String n = ((EntityPlayer) playerObj).getCommandSenderName();
            if (n != null) return n;
        }
        return "";
    }

    private static String stripBlueprintSuffix(String fileName) {
        if (fileName == null) return "";
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(PUBLIC_SUFFIX)) {
            return fileName.substring(0, fileName.length() - PUBLIC_SUFFIX.length());
        }
        if (lower.endsWith(NATIVE_SUFFIX)) {
            return fileName.substring(0, fileName.length() - NATIVE_SUFFIX.length());
        }
        return fileName;
    }

    private static String stripExtension(String fileName) {
        if (fileName == null) return "";
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String detectGtmbModVersion() {
        String ver = ExtReflectUtil.detectModVersion("gtmb");
        if (ver != null && !ver.isEmpty()) {
            return ver;
        }
        try {
            return Loader.isModLoaded("gtmb") ? "unknown" : "not_loaded";
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return "not_loaded";
        }
    }

    // ---- Reflection & Primitive Utilities ----

    private static Class<?> loadClass(String name) {
        return ExtReflectUtil.loadClass(name);
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) return null;
        for (Class<?> p : params) {
            if (p == null) return null;
        }
        return ExtReflectUtil.findMethod(cls, name, params);
    }

    private static Constructor<?> findConstructor(Class<?> cls, Class<?>... params) {
        if (cls == null) return null;
        for (Class<?> p : params) {
            if (p == null) return null;
        }
        try {
            Constructor<?> c = cls.getDeclaredConstructor(params);
            c.setAccessible(true);
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        return ExtReflectUtil.findField(cls, name);
    }

    private static Object getField(Field f, Object target) {
        if (f == null) return null;
        try {
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int intField(Field f, Object target, int def) {
        Object v = getField(f, target);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    private static long longField(Field f, Object target, long def) {
        Object v = getField(f, target);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static boolean boolField(Field f, Object target, boolean def) {
        Object v = getField(f, target);
        return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
    }

    private static Object invokeObj(Method m, Object target, Object... args) {
        if (m == null) return null;
        try {
            return m.invoke(target, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String invokeStr(Method m, Object target, String def, Object... args) {
        Object v = invokeObj(m, target, args);
        return v != null ? String.valueOf(v) : def;
    }

    private static int invokeInt(Method m, Object target, int def, Object... args) {
        Object v = invokeObj(m, target, args);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    private static long invokeLong(Method m, Object target, long def, Object... args) {
        Object v = invokeObj(m, target, args);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static boolean invokeBool(Method m, Object target, boolean def, Object... args) {
        Object v = invokeObj(m, target, args);
        return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
    }

    private static String jsonStr(JsonObject obj, String key, String def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsString();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int jsonInt(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean jsonBool(JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static void putIfAbsent(Map<String, Object> m, String key, Object val) {
        if (!m.containsKey(key) && val != null && !String.valueOf(val).isEmpty()) {
            m.put(key, val);
        }
    }

    private static String strVal(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static long longVal(Object v, long def) {
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long parseLongSafe(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static String safeErrorMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return (msg != null && !msg.trim().isEmpty()) ? msg.trim() : cur.getClass().getSimpleName();
    }
}
