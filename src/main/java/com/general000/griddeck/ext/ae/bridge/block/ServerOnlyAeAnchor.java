package com.general000.griddeck.ext.ae.bridge.block;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.general000.griddeck.core.util.ExtReflectUtil;
import com.general000.griddeck.ext.ae.service.AeGuard;
import com.mojang.authlib.GameProfile;

import appeng.api.AEApi;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import appeng.api.util.AECableType;

/**
 * Anchorless AE2 network handle discovered from live AE2 grids ({@code TickHandler.INSTANCE.getGridList()}
 * or loaded chunk {@code chunkTileEntityMap}) when {@code compat.serverOnlyMode = true}.
 * Registers zero custom blocks/items/TileEntities and uses a standard AE2 {@link MachineSource}.
 *
 * <p>Auto-detects network owner reflectively via AE2 {@code ISecurityGrid} when a powered Security Terminal
 * is attached; otherwise reports {@code ""} (OP-only under permanent strict isolation until assigned in
 * Admin Console {@code networks.json}).</p>
 */
public final class ServerOnlyAeAnchor implements AeNetworkAnchor {

    private static final long OWNER_CACHE_TTL_MS = 15_000L;

    private final String bridgeId;
    private final String coordAliasId;
    private final IGridNode directNode;
    private final TileEntity hostTile;
    private final IGridHost gridHost;
    private final ForgeDirection nodeSide;
    private final World fallbackWorld;
    private final int dim;
    private final int x;
    private final int y;
    private final int z;
    private final String hostLabel;
    private final MachineSource actionSource;

    private volatile String cachedOwner = "";
    private volatile long ownerCheckedAtMs = 0L;

    public ServerOnlyAeAnchor(
        String bridgeId,
        IGridNode directNode,
        TileEntity hostTile,
        IGridHost gridHost,
        ForgeDirection nodeSide,
        World world,
        int dim,
        int x,
        int y,
        int z,
        String hostLabel) {
        this(bridgeId, null, directNode, hostTile, gridHost, nodeSide, world, dim, x, y, z, hostLabel);
    }

    public ServerOnlyAeAnchor(
        String bridgeId,
        String coordAliasId,
        IGridNode directNode,
        TileEntity hostTile,
        IGridHost gridHost,
        ForgeDirection nodeSide,
        World world,
        int dim,
        int x,
        int y,
        int z,
        String hostLabel) {
        this.bridgeId = bridgeId;
        this.coordAliasId = coordAliasId;
        this.directNode = directNode;
        this.hostTile = hostTile;
        this.gridHost = gridHost;
        this.nodeSide = nodeSide != null ? nodeSide : ForgeDirection.UNKNOWN;
        this.fallbackWorld = world;
        this.dim = dim;
        this.x = x;
        this.y = y;
        this.z = z;
        this.hostLabel = (hostLabel != null && !hostLabel.trim().isEmpty()) ? hostLabel.trim() : "ME 网络";

        final IActionHost actionHost = (gridHost instanceof IActionHost)
            ? (IActionHost) gridHost
            : new IActionHost() {
                @Override
                public IGridNode getActionableNode() {
                    return resolveGridNode();
                }

                @Override
                public IGridNode getGridNode(ForgeDirection dir) {
                    return gridHost != null ? gridHost.getGridNode(dir) : resolveGridNode();
                }

                @Override
                public AECableType getCableConnectionType(ForgeDirection dir) {
                    return gridHost != null ? gridHost.getCableConnectionType(dir) : AECableType.NONE;
                }

                @Override
                public void securityBreak() {
                    if (gridHost != null) {
                        gridHost.securityBreak();
                    }
                }
            };
        this.actionSource = new MachineSource(actionHost);
    }

    private IGridNode resolveGridNode() {
        if (hostTile != null) {
            if (hostTile.isInvalid() || hostTile.getWorldObj() == null) {
                return null;
            }
            if (gridHost != null) {
                try {
                    IGridNode node = gridHost.getGridNode(nodeSide);
                    if (node != null) return node;
                    if (nodeSide != ForgeDirection.UNKNOWN) {
                        node = gridHost.getGridNode(ForgeDirection.UNKNOWN);
                        if (node != null) return node;
                    }
                    for (ForgeDirection dir : ForgeDirection.VALID_DIRECTIONS) {
                        node = gridHost.getGridNode(dir);
                        if (node != null) return node;
                    }
                } catch (Throwable t) {
                    AeGuard.warnOnce("serverOnly.resolveNode.host", "Failed resolving IGridNode from host", t);
                }
            }
        }
        if (directNode != null) {
            try {
                if (directNode.getGrid() != null) {
                    return directNode;
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("serverOnly.resolveNode.direct", "Failed resolving direct IGridNode", t);
            }
        }
        return null;
    }

    @Override
    public String getBridgeId() {
        return bridgeId;
    }

    @Override
    public String getDisplayName() {
        String custom = BridgeAnchorRegistry.getVirtualCustomName(bridgeId);
        if ((custom == null || custom.trim().isEmpty()) && coordAliasId != null && !coordAliasId.equals(bridgeId)) {
            custom = BridgeAnchorRegistry.getVirtualCustomName(coordAliasId);
        }
        if (custom != null && !custom.trim().isEmpty()) {
            return custom.trim();
        }
        return hostLabel + " (" + x + ", " + y + ", " + z + " | D" + dim + ")";
    }

    @Override
    public void setCustomName(String name) {
        BridgeAnchorRegistry.setVirtualCustomName(bridgeId, name);
    }

    @Override
    public String getOwnerPlayer() {
        long now = System.currentTimeMillis();
        if (ownerCheckedAtMs > 0L && (now - ownerCheckedAtMs) < OWNER_CACHE_TTL_MS) {
            return cachedOwner;
        }
        String detected = detectOwnerFromSecurityGrid(getActiveGrid());
        cachedOwner = detected != null ? detected : "";
        ownerCheckedAtMs = now;
        return cachedOwner;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static String detectOwnerFromSecurityGrid(IGrid grid) {
        if (grid == null) {
            return "";
        }
        try {
            Class<?> secGridClass = ExtReflectUtil.loadClass("appeng.api.networking.security.ISecurityGrid");
            if (secGridClass == null) {
                return "";
            }
            Object secGrid = grid.getCache((Class) secGridClass);
            if (secGrid == null) {
                return "";
            }
            Method mAvail = ExtReflectUtil.findMethod(secGrid.getClass(), "isAvailable");
            if (mAvail == null) {
                return "";
            }
            Object avail = mAvail.invoke(secGrid);
            if (!Boolean.TRUE.equals(avail)) {
                return "";
            }
            Method mOwner = ExtReflectUtil.findMethod(secGrid.getClass(), "getOwner");
            if (mOwner == null) {
                return "";
            }
            Object ownerObj = mOwner.invoke(secGrid);
            if (!(ownerObj instanceof Number)) {
                return "";
            }
            int ownerId = ((Number) ownerObj).intValue();
            if (ownerId < 0) {
                return "";
            }
            return resolveAePlayerId(ownerId);
        } catch (Throwable t) {
            AeGuard.warnOnce("serverOnly.securityGrid.owner", "Reflective ISecurityGrid owner detection failed", t);
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static String resolveAePlayerId(int aePlayerId) {
        // 1. Try AE2 IPlayerRegistry via AEApi.instance().registries().players()
        Object playerRegistry = null;
        try {
            Object registries = AEApi.instance().registries();
            if (registries != null) {
                Method mPlayers = ExtReflectUtil.findMethod(registries.getClass(), "players");
                if (mPlayers != null) {
                    playerRegistry = mPlayers.invoke(registries);
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("serverOnly.playerRegistry", "AEApi.registries().players() failed", t);
        }

        if (playerRegistry != null) {
            // 1a. findPlayer(int) -> EntityPlayer (online)
            try {
                Method mFindPlayer = ExtReflectUtil.findMethod(playerRegistry.getClass(), "findPlayer", int.class);
                if (mFindPlayer != null) {
                    Object ep = mFindPlayer.invoke(playerRegistry, Integer.valueOf(aePlayerId));
                    if (ep instanceof EntityPlayer) {
                        String name = ((EntityPlayer) ep).getCommandSenderName();
                        if (name != null && !name.trim().isEmpty()) {
                            return name.trim();
                        }
                    }
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("serverOnly.playerReg.findPlayer", "IPlayerRegistry.findPlayer(int) failed", t);
            }

            // 1b. Try profile/UUID lookup methods on IPlayerRegistry
            String fromReg = resolveFromProfileMethods(playerRegistry, aePlayerId);
            if (!fromReg.isEmpty()) {
                return fromReg;
            }
        }

        // 2. Try AE2 WorldData.instance().playerData() (both online getPlayerFromID and offline playerMapping UUID)
        try {
            Class<?> wdCls = ExtReflectUtil.loadClass("appeng.core.worlddata.WorldData");
            if (wdCls != null) {
                Method mInst = ExtReflectUtil.findMethod(wdCls, "instance");
                Object wd = mInst != null ? mInst.invoke(null) : null;
                if (wd != null) {
                    Method mPd = ExtReflectUtil.findMethod(wd.getClass(), "playerData");
                    Object pd = mPd != null ? mPd.invoke(wd) : null;
                    if (pd != null) {
                        String fromPd = resolveFromProfileMethods(pd, aePlayerId);
                        if (!fromPd.isEmpty()) {
                            return fromPd;
                        }
                        // Offline player lookup via PlayerData.playerMapping.get(int) -> Optional<UUID>
                        Field fMapping = ExtReflectUtil.findField(pd.getClass(), "playerMapping");
                        if (fMapping != null) {
                            Object mapping = fMapping.get(pd);
                            if (mapping != null) {
                                Method mGet = ExtReflectUtil.findMethod(mapping.getClass(), "get", int.class);
                                if (mGet != null) {
                                    Object opt = mGet.invoke(mapping, Integer.valueOf(aePlayerId));
                                    if (opt instanceof com.google.common.base.Optional) {
                                        com.google.common.base.Optional<?> guavaOpt = (com.google.common.base.Optional<?>) opt;
                                        if (guavaOpt.isPresent() && guavaOpt.get() instanceof UUID) {
                                            String resolved = resolveUuidOnServer((UUID) guavaOpt.get());
                                            if (!resolved.isEmpty()) {
                                                return resolved;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("serverOnly.worldData.playerData", "AE2 WorldData.playerData() lookup failed", t);
        }

        // 3. Fallback: match online server players via IPlayerRegistry.getID(EntityPlayer)
        if (playerRegistry != null) {
            try {
                Method mGetId = ExtReflectUtil.findMethod(playerRegistry.getClass(), "getID", EntityPlayer.class);
                MinecraftServer server = MinecraftServer.getServer();
                if (mGetId != null && server != null && server.getConfigurationManager() != null) {
                    List<EntityPlayerMP> online = server.getConfigurationManager().playerEntityList;
                    if (online != null) {
                        for (int i = 0; i < online.size(); i++) {
                            EntityPlayerMP p = online.get(i);
                            if (p == null) continue;
                            Object pid = mGetId.invoke(playerRegistry, p);
                            if (pid instanceof Number && ((Number) pid).intValue() == aePlayerId) {
                                String name = p.getCommandSenderName();
                                if (name != null && !name.trim().isEmpty()) {
                                    return name.trim();
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("serverOnly.playerReg.getID", "IPlayerRegistry.getID(EntityPlayer) fallback failed", t);
            }
        }
        return "";
    }

    private static String resolveFromProfileMethods(Object target, int aePlayerId) {
        if (target == null) {
            return "";
        }
        String[] methods = new String[] { "getProfile", "findProfile", "getProfileId", "getPlayerFromID", "getUsername" };
        for (int i = 0; i < methods.length; i++) {
            Method m = ExtReflectUtil.findMethod(target.getClass(), methods[i], int.class);
            if (m == null) continue;
            try {
                Object val = m.invoke(target, Integer.valueOf(aePlayerId));
                if (val == null) continue;
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (!s.isEmpty()) return s;
                } else if (val instanceof EntityPlayer) {
                    String s = ((EntityPlayer) val).getCommandSenderName();
                    if (s != null && !s.trim().isEmpty()) return s.trim();
                } else if (val instanceof GameProfile) {
                    GameProfile gp = (GameProfile) val;
                    if (gp.getName() != null && !gp.getName().trim().isEmpty()) {
                        return gp.getName().trim();
                    }
                    if (gp.getId() != null) {
                        String resolved = resolveUuidOnServer(gp.getId());
                        if (!resolved.isEmpty()) return resolved;
                    }
                } else if (val instanceof UUID) {
                    String resolved = resolveUuidOnServer((UUID) val);
                    if (!resolved.isEmpty()) return resolved;
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("serverOnly.profile." + methods[i], "AE2 player profile lookup failed", t);
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static String resolveUuidOnServer(UUID uuid) {
        if (uuid == null) {
            return "";
        }
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null) {
                return "";
            }
            if (server.getConfigurationManager() != null) {
                List<EntityPlayerMP> online = server.getConfigurationManager().playerEntityList;
                if (online != null) {
                    for (int i = 0; i < online.size(); i++) {
                        EntityPlayerMP p = online.get(i);
                        if (p != null && uuid.equals(p.getUniqueID())) {
                            String n = p.getCommandSenderName();
                            if (n != null && !n.trim().isEmpty()) {
                                return n.trim();
                            }
                        }
                    }
                }
            }
            Object profileCache = server.func_152358_ax();
            if (profileCache != null) {
                Method mByUuid = ExtReflectUtil.findMethod(profileCache.getClass(), "func_152652_a", UUID.class);
                if (mByUuid != null) {
                    Object gpObj = mByUuid.invoke(profileCache, uuid);
                    if (gpObj instanceof GameProfile) {
                        String n = ((GameProfile) gpObj).getName();
                        if (n != null && !n.trim().isEmpty()) {
                            return n.trim();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("serverOnly.uuidResolve", "MinecraftServer UUID->username resolution failed", t);
        }
        return "";
    }

    @Override
    public World getAnchorWorld() {
        if (hostTile != null && !hostTile.isInvalid() && hostTile.getWorldObj() != null) {
            return hostTile.getWorldObj();
        }
        IGridNode node = resolveGridNode();
        if (node != null) {
            try {
                World w = node.getWorld();
                if (w != null) return w;
            } catch (Throwable t) {
                AeGuard.warnOnce("serverOnly.nodeWorld", "IGridNode.getWorld() failed", t);
            }
        }
        return fallbackWorld;
    }

    @Override
    public int getDimId() {
        return dim;
    }

    @Override
    public int getPosX() {
        return x;
    }

    @Override
    public int getPosY() {
        return y;
    }

    @Override
    public int getPosZ() {
        return z;
    }

    @Override
    public IGrid getActiveGrid() {
        IGridNode node = resolveGridNode();
        return node != null ? node.getGrid() : null;
    }

    @Override
    public boolean isBridgeActive() {
        IGridNode node = resolveGridNode();
        return node != null && node.isActive() && node.getGrid() != null;
    }

    @Override
    public MachineSource getActionSource() {
        return actionSource;
    }

    @Override
    public boolean isVirtual() {
        return true;
    }
}
