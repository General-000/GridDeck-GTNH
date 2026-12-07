package com.general000.griddeck.network;

import java.util.ArrayList;
import java.util.List;

import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.icon.IconCache;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

public final class GridDeckNetwork {

    public static final SimpleNetworkWrapper CHANNEL = NetworkRegistry.INSTANCE.newSimpleChannel(GridDeckMod.MODID);

    private GridDeckNetwork() {}

    public static void init() {
        CHANNEL.registerMessage(PacketRequestIcons.Handler.class, PacketRequestIcons.class, 0, Side.CLIENT);
        CHANNEL.registerMessage(PacketUploadIcon.Handler.class, PacketUploadIcon.class, 1, Side.SERVER);
    }

    public static final class PacketRequestIcons implements IMessage {

        public List<IconCache.IconDescriptor> items = new ArrayList<IconCache.IconDescriptor>();

        public PacketRequestIcons() {}

        public PacketRequestIcons(List<IconCache.IconDescriptor> items) {
            if (items != null) {
                this.items = items;
            }
        }

        @Override
        public void fromBytes(ByteBuf buf) {
            int count = Math.min(16, Math.max(0, buf.readUnsignedByte()));
            items = new ArrayList<IconCache.IconDescriptor>(count);
            for (int i = 0; i < count; i++) {
                String key = ByteBufUtils.readUTF8String(buf);
                String kind = ByteBufUtils.readUTF8String(buf);
                String regName = ByteBufUtils.readUTF8String(buf);
                int meta = buf.readInt();
                items.add(new IconCache.IconDescriptor(key, kind, regName, meta));
            }
        }

        @Override
        public void toBytes(ByteBuf buf) {
            int count = Math.min(16, items.size());
            buf.writeByte(count);
            for (int i = 0; i < count; i++) {
                IconCache.IconDescriptor d = items.get(i);
                ByteBufUtils.writeUTF8String(buf, d.key);
                ByteBufUtils.writeUTF8String(buf, d.kind);
                ByteBufUtils.writeUTF8String(buf, d.regName);
                buf.writeInt(d.meta);
            }
        }

        public static final class Handler implements IMessageHandler<PacketRequestIcons, IMessage> {

            @Override
            public IMessage onMessage(PacketRequestIcons message, MessageContext ctx) {
                GridDeckMod.proxy.enqueueClientIconRequests(message.items);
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
                IconCache.storePng(message.key, message.png);
                return null;
            }
        }
    }
}
