package com.general000.griddeck.core.asset;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Forge SimpleNetworkWrapper channel syncing on-demand 32x32 icon renders AND localized display names
 * (zh_CN / GregTech.lang / resource pack names) from connected clients to dedicated servers.
 */
public final class IconSyncNetwork {

    public static final SimpleNetworkWrapper CHANNEL = NetworkRegistry.INSTANCE.newSimpleChannel("griddeck");

    private static volatile Consumer<List<AssetCacheService.IconDescriptor>> clientIconHandler;
    private static volatile Consumer<List<AssetCacheService.IconDescriptor>> clientNameHandler;
    private static volatile AssetCacheService serverCache;
    private static boolean initialized = false;

    private IconSyncNetwork() {}

    public static synchronized void init(AssetCacheService cache,
        Consumer<List<AssetCacheService.IconDescriptor>> onClientIcons) {
        serverCache = cache;
        clientIconHandler = onClientIcons;
        if (!initialized) {
            CHANNEL.registerMessage(PacketRequestIcons.Handler.class, PacketRequestIcons.class, 0, Side.CLIENT);
            CHANNEL.registerMessage(PacketUploadIcon.Handler.class, PacketUploadIcon.class, 1, Side.SERVER);
            CHANNEL.registerMessage(PacketRequestNames.Handler.class, PacketRequestNames.class, 2, Side.CLIENT);
            CHANNEL.registerMessage(PacketUploadNames.Handler.class, PacketUploadNames.class, 3, Side.SERVER);
            initialized = true;
        }
    }

    public static void setClientRequestHandler(Consumer<List<AssetCacheService.IconDescriptor>> handler) {
        clientIconHandler = handler;
    }

    public static void setClientNameHandler(Consumer<List<AssetCacheService.IconDescriptor>> handler) {
        clientNameHandler = handler;
    }

    public static final class PacketRequestIcons implements IMessage {

        public List<AssetCacheService.IconDescriptor> items = new ArrayList<AssetCacheService.IconDescriptor>();

        public PacketRequestIcons() {}

        public PacketRequestIcons(List<AssetCacheService.IconDescriptor> items) {
            if (items != null) this.items = items;
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            int count = Math.min(16, Math.max(0, buf.readUnsignedByte()));
            items = new ArrayList<AssetCacheService.IconDescriptor>(count);
            for (int i = 0; i < count; i++) {
                String key = ByteBufUtils.readUTF8String(buf);
                String kind = ByteBufUtils.readUTF8String(buf);
                String regName = ByteBufUtils.readUTF8String(buf);
                int meta = buf.readInt();
                items.add(new AssetCacheService.IconDescriptor(key, kind, regName, meta));
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(16, items.size());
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
            key = ByteBufUtils.readUTF8String(buf);
            int len = buf.readUnsignedShort();
            if (len > 16384) {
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
                if (cache != null) cache.storePng(message.key, message.png);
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
            int count = Math.min(64, Math.max(0, buf.readUnsignedByte()));
            items = new ArrayList<AssetCacheService.IconDescriptor>(count);
            for (int i = 0; i < count; i++) {
                String key = ByteBufUtils.readUTF8String(buf);
                String kind = ByteBufUtils.readUTF8String(buf);
                String regName = ByteBufUtils.readUTF8String(buf);
                int meta = buf.readInt();
                items.add(new AssetCacheService.IconDescriptor(key, kind, regName, meta));
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(64, items.size());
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
            int count = Math.min(64, Math.max(0, buf.readUnsignedByte()));
            names = new LinkedHashMap<String, String>(count);
            for (int i = 0; i < count; i++) {
                String k = ByteBufUtils.readUTF8String(buf);
                String v = ByteBufUtils.readUTF8String(buf);
                names.put(k, v);
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(64, names.size());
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
                if (cache != null) cache.storeLocalizedNames(message.names);
                return null;
            }
        }
    }
}
