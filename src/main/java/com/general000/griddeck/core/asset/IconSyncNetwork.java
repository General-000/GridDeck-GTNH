package com.general000.griddeck.core.asset;

import java.util.ArrayList;
import java.util.List;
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
 * Forge SimpleNetworkWrapper channel syncing on-demand 32x32 icon render requests between server and clients.
 * Decoupled from client classes via registered callback so {@code core/} never imports {@code net.minecraft.client.*}.
 */
public final class IconSyncNetwork {

    public static final SimpleNetworkWrapper CHANNEL = NetworkRegistry.INSTANCE.newSimpleChannel("griddeck");

    private static volatile Consumer<List<AssetCacheService.IconDescriptor>> clientRequestHandler;
    private static volatile AssetCacheService serverCache;
    private static boolean initialized = false;

    private IconSyncNetwork() {}

    public static synchronized void init(AssetCacheService cache,
        Consumer<List<AssetCacheService.IconDescriptor>> onClientRequests) {
        serverCache = cache;
        clientRequestHandler = onClientRequests;
        if (!initialized) {
            CHANNEL.registerMessage(PacketRequestIcons.Handler.class, PacketRequestIcons.class, 0, Side.CLIENT);
            CHANNEL.registerMessage(PacketUploadIcon.Handler.class, PacketUploadIcon.class, 1, Side.SERVER);
            initialized = true;
        }
    }

    public static void setClientRequestHandler(Consumer<List<AssetCacheService.IconDescriptor>> handler) {
        clientRequestHandler = handler;
    }

    public static final class PacketRequestIcons implements IMessage {

        public List<AssetCacheService.IconDescriptor> items = new ArrayList<AssetCacheService.IconDescriptor>();

        public PacketRequestIcons() {}

        public PacketRequestIcons(List<AssetCacheService.IconDescriptor> items) {
            if (items != null) {
                this.items = items;
            }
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
                Consumer<List<AssetCacheService.IconDescriptor>> h = clientRequestHandler;
                if (h != null) {
                    h.accept(message.items);
                }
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
                if (cache != null) {
                    cache.storePng(message.key, message.png);
                }
                return null;
            }
        }
    }
}
