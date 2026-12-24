package com.general000.griddeck.core.asset;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.entity.player.EntityPlayerMP;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Forge SimpleNetworkWrapper channel syncing on-demand 32x32 icon renders, localized display names,
 * and OP/authorized {@code zh_CN} dictionary bundles from connected clients to dedicated servers.
 */
public final class IconSyncNetwork {

    public static final SimpleNetworkWrapper CHANNEL = NetworkRegistry.INSTANCE.newSimpleChannel("griddeck");

    private static volatile Consumer<List<AssetCacheService.IconDescriptor>> clientIconHandler;
    private static volatile Consumer<List<AssetCacheService.IconDescriptor>> clientNameHandler;
    private static volatile BiConsumer<String, Boolean> clientLangCheckHandler;
    private static volatile Predicate<String> serverOpChecker;
    private static volatile AssetCacheService serverCache;
    private static boolean initialized = false;

    private IconSyncNetwork() {}

    public static synchronized void init(AssetCacheService cache,
        Consumer<List<AssetCacheService.IconDescriptor>> onClientIcons) {
        serverCache = cache;
        // Preserve handler already registered by ClientProxy when onClientIcons is null
        if (onClientIcons != null) {
            clientIconHandler = onClientIcons;
        }
        if (!initialized) {
            CHANNEL.registerMessage(PacketRequestIcons.Handler.class, PacketRequestIcons.class, 0, Side.CLIENT);
            CHANNEL.registerMessage(PacketUploadIcon.Handler.class, PacketUploadIcon.class, 1, Side.SERVER);
            CHANNEL.registerMessage(PacketRequestNames.Handler.class, PacketRequestNames.class, 2, Side.CLIENT);
            CHANNEL.registerMessage(PacketUploadNames.Handler.class, PacketUploadNames.class, 3, Side.SERVER);
            CHANNEL.registerMessage(PacketLangSyncCheck.Handler.class, PacketLangSyncCheck.class, 4, Side.CLIENT);
            CHANNEL.registerMessage(PacketUploadLangChunk.Handler.class, PacketUploadLangChunk.class, 5, Side.SERVER);
            initialized = true;
        }
    }

    public static void setOpChecker(Predicate<String> checker) {
        serverOpChecker = checker;
    }

    public static void setClientRequestHandler(Consumer<List<AssetCacheService.IconDescriptor>> handler) {
        clientIconHandler = handler;
    }

    public static void setClientNameHandler(Consumer<List<AssetCacheService.IconDescriptor>> handler) {
        clientNameHandler = handler;
    }

    public static void setClientLangCheckHandler(BiConsumer<String, Boolean> handler) {
        clientLangCheckHandler = handler;
    }

    public static final class PacketRequestIcons implements IMessage {

        public List<AssetCacheService.IconDescriptor> items = new ArrayList<AssetCacheService.IconDescriptor>();

        public PacketRequestIcons() {}

        public PacketRequestIcons(List<AssetCacheService.IconDescriptor> items) {
            if (items != null) this.items = items;
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            if (buf.readableBytes() < 1) {
                items = new ArrayList<AssetCacheService.IconDescriptor>();
                return;
            }
            int count = Math.min(32, Math.max(0, buf.readUnsignedByte()));
            items = new ArrayList<AssetCacheService.IconDescriptor>(count);
            for (int i = 0; i < count; i++) {
                if (buf.readableBytes() < 6) break;
                String key = ByteBufUtils.readUTF8String(buf);
                String kind = ByteBufUtils.readUTF8String(buf);
                String regName = ByteBufUtils.readUTF8String(buf);
                if (buf.readableBytes() < 4) break;
                int meta = buf.readInt();
                items.add(new AssetCacheService.IconDescriptor(key, kind, regName, meta));
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(32, items.size());
            buf.writeByte(count);
            for (int i = 0; i < count; i++) {
                AssetCacheService.IconDescriptor d = items.get(i);
                ByteBufUtils.writeUTF8String(buf, d.key);
                ByteBufUtils.writeUTF8String(buf, d.kind);
                ByteBufUtils.writeUTF8String(buf, d.regName);
                buf.writeInt(d.meta);
            }
        }

        public static final class Handler implements IMessageHandler<PacketRequestIcons, IMessage> {
            @Override
            public IMessage onMessage(PacketRequestIcons message, MessageContext ctx) {
                Consumer<List<AssetCacheService.IconDescriptor>> h = clientIconHandler;
                if (h != null) h.accept(message.items);
                return null;
            }
        }
    }

    public static final class PacketUploadIcon implements IMessage {

        public String key = "";
        public byte[] png = new byte[0];

        public PacketUploadIcon() {}

        public PacketUploadIcon(String key, byte[] png) {
            this.key = key != null ? key : "";
            this.png = png != null ? png : new byte[0];
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            if (buf.readableBytes() < 3) {
                key = "";
                png = new byte[0];
                return;
            }
            key = ByteBufUtils.readUTF8String(buf);
            if (buf.readableBytes() < 2) {
                png = new byte[0];
                return;
            }
            int len = buf.readUnsignedShort();
            if (len > 16384 || buf.readableBytes() < len) {
                png = new byte[0];
                return;
            }
            png = new byte[len];
            buf.readBytes(png);
        }

        @Override
        public void toBytes(ByteBuf buf) {
            ByteBufUtils.writeUTF8String(buf, key);
            int len = Math.min(16384, png.length);
            buf.writeShort(len);
            buf.writeBytes(png, 0, len);
        }

        public static final class Handler implements IMessageHandler<PacketUploadIcon, IMessage> {
            @Override
            public IMessage onMessage(PacketUploadIcon message, MessageContext ctx) {
                AssetCacheService cache = serverCache;
                if (cache != null) {
                    cache.storePngFromClient(message.key, message.png);
                }
                return null;
            }
        }
    }

    public static final class PacketRequestNames implements IMessage {

        public List<AssetCacheService.IconDescriptor> items = new ArrayList<AssetCacheService.IconDescriptor>();

        public PacketRequestNames() {}

        public PacketRequestNames(List<AssetCacheService.IconDescriptor> items) {
            if (items != null) this.items = items;
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            if (buf.readableBytes() < 1) {
                items = new ArrayList<AssetCacheService.IconDescriptor>();
                return;
            }
            int count = Math.min(128, Math.max(0, buf.readUnsignedByte()));
            items = new ArrayList<AssetCacheService.IconDescriptor>(count);
            for (int i = 0; i < count; i++) {
                if (buf.readableBytes() < 6) break;
                String key = ByteBufUtils.readUTF8String(buf);
                String kind = ByteBufUtils.readUTF8String(buf);
                String regName = ByteBufUtils.readUTF8String(buf);
                if (buf.readableBytes() < 4) break;
                int meta = buf.readInt();
                items.add(new AssetCacheService.IconDescriptor(key, kind, regName, meta));
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(128, items.size());
            buf.writeByte(count);
            for (int i = 0; i < count; i++) {
                AssetCacheService.IconDescriptor d = items.get(i);
                ByteBufUtils.writeUTF8String(buf, d.key);
                ByteBufUtils.writeUTF8String(buf, d.kind);
                ByteBufUtils.writeUTF8String(buf, d.regName);
                buf.writeInt(d.meta);
            }
        }

        public static final class Handler implements IMessageHandler<PacketRequestNames, IMessage> {
            @Override
            public IMessage onMessage(PacketRequestNames message, MessageContext ctx) {
                Consumer<List<AssetCacheService.IconDescriptor>> h = clientNameHandler;
                if (h != null) h.accept(message.items);
                return null;
            }
        }
    }

    public static final class PacketUploadNames implements IMessage {

        public Map<String, String> names = new LinkedHashMap<String, String>();

        public PacketUploadNames() {}

        public PacketUploadNames(Map<String, String> names) {
            if (names != null) this.names = names;
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            if (buf.readableBytes() < 1) {
                names = new LinkedHashMap<String, String>();
                return;
            }
            int count = Math.min(128, Math.max(0, buf.readUnsignedByte()));
            names = new LinkedHashMap<String, String>(count);
            for (int i = 0; i < count; i++) {
                if (buf.readableBytes() < 2) break;
                String k = ByteBufUtils.readUTF8String(buf);
                if (buf.readableBytes() < 1) break;
                String v = ByteBufUtils.readUTF8String(buf);
                names.put(k, v);
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(128, names.size());
            buf.writeByte(count);
            int sent = 0;
            for (Map.Entry<String, String> e : names.entrySet()) {
                if (sent >= count) break;
                ByteBufUtils.writeUTF8String(buf, e.getKey());
                ByteBufUtils.writeUTF8String(buf, e.getValue());
                sent++;
            }
        }

        public static final class Handler implements IMessageHandler<PacketUploadNames, IMessage> {
            @Override
            public IMessage onMessage(PacketUploadNames message, MessageContext ctx) {
                AssetCacheService cache = serverCache;
                if (cache != null) {
                    cache.storeLocalizedNamesFromClient(message.names);
                }
                return null;
            }
        }
    }

    /**
     * Server -&gt; Client handshake requesting a {@code zh_CN} dictionary sync if the server fingerprint differs.
     */
    public static final class PacketLangSyncCheck implements IMessage {

        public String serverFingerprint = "";
        public boolean force = false;

        public PacketLangSyncCheck() {}

        public PacketLangSyncCheck(String serverFingerprint, boolean force) {
            this.serverFingerprint = serverFingerprint != null ? serverFingerprint : "";
            this.force = force;
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            if (buf.readableBytes() < 2) {
                serverFingerprint = "";
                force = false;
                return;
            }
            serverFingerprint = ByteBufUtils.readUTF8String(buf);
            force = buf.readableBytes() >= 1 && buf.readBoolean();
        }

        @Override
        public void toBytes(ByteBuf buf) {
            ByteBufUtils.writeUTF8String(buf, serverFingerprint);
            buf.writeBoolean(force);
        }

        public static final class Handler implements IMessageHandler<PacketLangSyncCheck, IMessage> {
            @Override
            public IMessage onMessage(PacketLangSyncCheck message, MessageContext ctx) {
                BiConsumer<String, Boolean> h = clientLangCheckHandler;
                if (h != null) {
                    h.accept(message.serverFingerprint, Boolean.valueOf(message.force));
                }
                return null;
            }
        }
    }

    /**
     * Client -&gt; Server chunked GZIP UTF-8 {@code zh_CN} dictionary upload (22 KiB per chunk).
     * Restricted to OP players or players with an active server-initiated lang sync authorization.
     */
    public static final class PacketUploadLangChunk implements IMessage {

        public int transferId;
        public String fingerprint = "";
        public int chunkIndex;
        public int totalChunks;
        public byte[] data = new byte[0];

        public PacketUploadLangChunk() {}

        public PacketUploadLangChunk(int transferId, String fingerprint, int chunkIndex, int totalChunks, byte[] data) {
            this.transferId = transferId;
            this.fingerprint = fingerprint != null ? fingerprint : "";
            this.chunkIndex = chunkIndex;
            this.totalChunks = totalChunks;
            this.data = data != null ? data : new byte[0];
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            if (buf.readableBytes() < 11) {
                data = new byte[0];
                return;
            }
            transferId = buf.readInt();
            fingerprint = ByteBufUtils.readUTF8String(buf);
            if (buf.readableBytes() < 6) {
                data = new byte[0];
                return;
            }
            chunkIndex = buf.readUnsignedShort();
            totalChunks = buf.readUnsignedShort();
            int len = buf.readUnsignedShort();
            if (len > 28672 || buf.readableBytes() < len) {
                data = new byte[0];
                return;
            }
            data = new byte[len];
            buf.readBytes(data);
        }

        @Override
        public void toBytes(ByteBuf buf) {
            buf.writeInt(transferId);
            ByteBufUtils.writeUTF8String(buf, fingerprint);
            buf.writeShort(chunkIndex);
            buf.writeShort(totalChunks);
            int len = Math.min(28672, data.length);
            buf.writeShort(len);
            buf.writeBytes(data, 0, len);
        }

        public static final class Handler implements IMessageHandler<PacketUploadLangChunk, IMessage> {
            @Override
            public IMessage onMessage(PacketUploadLangChunk message, MessageContext ctx) {
                AssetCacheService cache = serverCache;
                if (cache == null || message.data == null || message.data.length == 0) {
                    return null;
                }
                EntityPlayerMP player = (ctx != null && ctx.getServerHandler() != null)
                    ? ctx.getServerHandler().playerEntity : null;
                if (player == null) {
                    return null;
                }
                String sender = player.getCommandSenderName();
                if (!isAuthorizedLangUploader(player, sender, cache)) {
                    return null;
                }
                cache.getLangService().receiveChunk(
                    sender, message.transferId, message.fingerprint,
                    message.chunkIndex, message.totalChunks, message.data);
                return null;
            }

            private static boolean isAuthorizedLangUploader(EntityPlayerMP player, String sender,
                AssetCacheService cache) {
                if (player.canCommandSenderUseCommand(2, "op")) {
                    return true;
                }
                Predicate<String> checker = serverOpChecker;
                if (checker != null) {
                    try {
                        if (checker.test(sender)) {
                            return true;
                        }
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                    }
                }
                return cache.getLangService().isLangUploadAuthorized(sender);
            }
        }
    }
}
