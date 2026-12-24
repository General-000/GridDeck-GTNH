package com.general000.griddeck.client.icon;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.entity.RenderItem;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.IIcon;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.asset.IconSyncNetwork;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.registry.GameRegistry;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Throttled, fault-tolerant 32x32 item/fluid PNG icon renderer using vanilla Framebuffer.
 * Renders at most 2 icons per frame at RenderTickEvent.END so FPS is unaffected.
 */
@SideOnly(Side.CLIENT)
public final class ClientIconRenderer {

    private static final int ICON_SIZE = 32;
    private static final int MAX_PER_FRAME = 6;
    private static final Pattern MC_COLOR = Pattern.compile("\u00A7[0-9A-FK-ORa-fk-or]");

    public static final ClientIconRenderer INSTANCE = new ClientIconRenderer();

    private static final ConcurrentLinkedQueue<AssetCacheService.IconDescriptor> QUEUE = new ConcurrentLinkedQueue<AssetCacheService.IconDescriptor>();
    private static final ConcurrentLinkedQueue<AssetCacheService.IconDescriptor> NAME_QUEUE = new ConcurrentLinkedQueue<AssetCacheService.IconDescriptor>();
    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();

    public static void resolveAndUploadNames(List<AssetCacheService.IconDescriptor> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (AssetCacheService.IconDescriptor desc : items) {
            if (desc != null && desc.key != null) {
                NAME_QUEUE.add(desc);
            }
        }
    }

    private void drainPendingNames() {
        if (NAME_QUEUE.isEmpty()) {
            return;
        }
        Map<String, String> resolved = new LinkedHashMap<String, String>();
        int count = 0;
        while (count < 128) {
            AssetCacheService.IconDescriptor desc = NAME_QUEUE.poll();
            if (desc == null) break;
            count++;
            try {
                String name = null;
                if ("fluid".equals(desc.kind)) {
                    Fluid f = FluidRegistry.getFluid(desc.regName);
                    if (f != null) {
                        name = f.getLocalizedName(new net.minecraftforge.fluids.FluidStack(f, 1000));
                    }
                } else {
                    ItemStack stack = resolveItemStack(desc.regName, desc.meta);
                    if (stack != null) {
                        name = stack.getDisplayName();
                    }
                }
                if (name != null) {
                    String clean = MC_COLOR.matcher(name).replaceAll("").trim();
                    if (!clean.isEmpty()) {
                        resolved.put(desc.key, clean);
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (!resolved.isEmpty()) {
            IconSyncNetwork.CHANNEL.sendToServer(new IconSyncNetwork.PacketUploadNames(resolved));
        }
    }

    private Framebuffer fbo;
    private ByteBuffer pixelBuf;
    private Framebuffer blockFaceFbo;
    private ByteBuffer blockFaceBuf;
    private RenderItem renderItem;
    private Object lastWorldRef;

    private ClientIconRenderer() {}

    public static void clearSessionState() {
        SEEN.clear();
        QUEUE.clear();
        NAME_QUEUE.clear();
        ClientLangSyncer.INSTANCE.resetOnDisconnect();
    }

    public static void enqueue(List<AssetCacheService.IconDescriptor> items) {
        if (items == null) {
            return;
        }
        for (AssetCacheService.IconDescriptor d : items) {
            if (d != null && d.key != null && SEEN.add(d.key)) {
                QUEUE.add(d);
            }
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null) {
            if (lastWorldRef != null) {
                lastWorldRef = null;
                clearSessionState();
            }
            return;
        }
        if (lastWorldRef != mc.theWorld) {
            lastWorldRef = mc.theWorld;
            SEEN.clear();
            QUEUE.clear();
            NAME_QUEUE.clear();
        }
        ClientLangSyncer.INSTANCE.drainOutgoingChunks();
    }

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.thePlayer == null) {
            return;
        }
        drainPendingNames();
        if (QUEUE.isEmpty() || !OpenGlHelper.isFramebufferEnabled()) {
            return;
        }
        int processed = 0;
        while (processed < MAX_PER_FRAME) {
            AssetCacheService.IconDescriptor desc = QUEUE.poll();
            if (desc == null) {
                break;
            }
            processed++;
            try {
                byte[] png = "block_face".equals(desc.kind)
                    ? renderBlockFaceStripPng(mc, desc)
                    : renderIconPng(mc, desc);
                if (png != null && png.length > 0 && png.length <= 16384) {
                    IconSyncNetwork.CHANNEL.sendToServer(new IconSyncNetwork.PacketUploadIcon(desc.key, png));
                } else {
                    SEEN.remove(desc.key);
                }
            } catch (Throwable t) {
                SEEN.remove(desc.key);
                GridDeckMod.LOG.debug("Skipping icon render for " + desc.key + ": " + t.getMessage());
            }
        }
    }

    private byte[] renderIconPng(Minecraft mc, AssetCacheService.IconDescriptor desc) throws Exception {
        if (fbo == null) {
            fbo = new Framebuffer(ICON_SIZE, ICON_SIZE, true);
            fbo.setFramebufferColor(0.0F, 0.0F, 0.0F, 0.0F);
        }
        if (pixelBuf == null) {
            pixelBuf = BufferUtils.createByteBuffer(ICON_SIZE * ICON_SIZE * 4);
        }
        if (renderItem == null) {
            renderItem = new RenderItem();
        }

        ItemStack itemStack = null;
        Fluid fluid = null;
        if ("fluid".equals(desc.kind)) {
            fluid = FluidRegistry.getFluid(desc.regName);
            if (fluid == null) {
                return null;
            }
        } else {
            itemStack = resolveItemStack(desc.regName, desc.meta);
            if (itemStack == null) {
                return null;
            }
        }

        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        try {
            fbo.bindFramebuffer(true);
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glLoadIdentity();
            GL11.glOrtho(0.0D, 16.0D, 16.0D, 0.0D, -1000.0D, 3000.0D);
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glLoadIdentity();
            GL11.glTranslatef(0.0F, 0.0F, -200.0F);

            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glEnable(GL12.GL_RESCALE_NORMAL);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);

            if (itemStack != null) {
                RenderHelper.enableGUIStandardItemLighting();
                renderItem.zLevel = 100.0F;
                renderItem.renderItemAndEffectIntoGUI(mc.fontRenderer, mc.getTextureManager(), itemStack, 0, 0);
                renderItem.zLevel = 0.0F;
                RenderHelper.disableStandardItemLighting();
            } else {
                renderFluidQuad(mc, fluid);
            }

            GL11.glFinish();
            pixelBuf.clear();
            GL11.glReadPixels(0, 0, ICON_SIZE, ICON_SIZE, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixelBuf);
        } finally {
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glPopMatrix();
            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glPopMatrix();
            GL11.glPopAttrib();
            mc.getFramebuffer().bindFramebuffer(true);
        }

        BufferedImage img = new BufferedImage(ICON_SIZE, ICON_SIZE, BufferedImage.TYPE_INT_ARGB);
        boolean anyVisible = false;
        for (int y = 0; y < ICON_SIZE; y++) {
            int srcY = ICON_SIZE - 1 - y;
            for (int x = 0; x < ICON_SIZE; x++) {
                int i = (srcY * ICON_SIZE + x) * 4;
                int r = pixelBuf.get(i) & 0xFF;
                int g = pixelBuf.get(i + 1) & 0xFF;
                int b = pixelBuf.get(i + 2) & 0xFF;
                int a = pixelBuf.get(i + 3) & 0xFF;
                if (a > 10) {
                    anyVisible = true;
                }
                img.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
            }
        }
        if (!anyVisible) {
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", bos);
        return bos.toByteArray();
    }

    private static void renderFluidQuad(Minecraft mc, Fluid fluid) {
        IIcon icon = fluid.getStillIcon();
        if (icon == null) {
            icon = fluid.getFlowingIcon();
        }
        if (icon == null) {
            return;
        }
        mc.getTextureManager().bindTexture(TextureMap.locationBlocksTexture);
        int color = fluid.getColor();
        float r = ((color >> 16) & 0xFF) / 255.0F;
        float g = ((color >> 8) & 0xFF) / 255.0F;
        float b = (color & 0xFF) / 255.0F;
        GL11.glDisable(GL11.GL_LIGHTING);
        GL11.glColor4f(r, g, b, 1.0F);
        Tessellator tess = Tessellator.instance;
        tess.startDrawingQuads();
        tess.addVertexWithUV(1, 15, 0, icon.getMinU(), icon.getMaxV());
        tess.addVertexWithUV(15, 15, 0, icon.getMaxU(), icon.getMaxV());
        tess.addVertexWithUV(15, 1, 0, icon.getMaxU(), icon.getMinV());
        tess.addVertexWithUV(1, 1, 0, icon.getMinU(), icon.getMinV());
        tess.draw();
    }

    private static ItemStack resolveItemStack(String regName, int meta) {
        if (regName == null || regName.isEmpty()) {
            return null;
        }
        int colon = regName.indexOf(':');
        Item item = null;
        if (colon > 0) {
            String modId = regName.substring(0, colon);
            String name = regName.substring(colon + 1);
            item = GameRegistry.findItem(modId, name);
            if (item == null) {
                Block block = GameRegistry.findBlock(modId, name);
                if (block != null) {
                    item = Item.getItemFromBlock(block);
                }
            }
        }
        if (item == null) {
            Object obj = Item.itemRegistry.getObject(regName);
            if (obj instanceof Item) {
                item = (Item) obj;
            }
        }
        return item != null ? new ItemStack(item, 1, Math.max(0, meta)) : null;
    }

    /**
     * Renders a compact 48x16 horizontal 3-face strip PNG ([TOP 16x16 | SIDE 16x16 | BOTTOM 16x16]) for
     * RTS-2 Web 3D real block texture atlasing. Falls back gracefully to isometric ItemStack rendering for
     * custom/GT5U blocks whose {@code Block.getIcon()} is unavailable.
     */
    private byte[] renderBlockFaceStripPng(Minecraft mc, AssetCacheService.IconDescriptor desc) throws Exception {
        final int w = 48;
        final int h = 16;
        if (blockFaceFbo == null) {
            blockFaceFbo = new Framebuffer(w, h, true);
            blockFaceFbo.setFramebufferColor(0.0F, 0.0F, 0.0F, 0.0F);
        }
        if (blockFaceBuf == null) {
            blockFaceBuf = BufferUtils.createByteBuffer(w * h * 4);
        }
        if (renderItem == null) {
            renderItem = new RenderItem();
        }

        Block block = resolveBlock(desc.regName);
        int meta = Math.max(0, desc.meta);
        boolean useItemFallback = (block == null) || "gregtech:gt.blockmachines".equals(desc.regName);
        IIcon top = null;
        IIcon side = null;
        IIcon bottom = null;
        if (!useItemFallback) {
            top = safeBlockIcon(block, 1, meta);
            side = safeBlockIcon(block, 2, meta);
            bottom = safeBlockIcon(block, 0, meta);
            if (top == null && side == null && bottom == null) {
                useItemFallback = true;
            } else {
                if (top == null) top = side != null ? side : bottom;
                if (side == null) side = top != null ? top : bottom;
                if (bottom == null) bottom = side != null ? side : top;
            }
        }

        ItemStack fallbackStack = useItemFallback ? resolveItemStack(desc.regName, meta) : null;
        if (useItemFallback && fallbackStack == null) {
            return null;
        }

        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        try {
            blockFaceFbo.bindFramebuffer(true);
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glLoadIdentity();
            GL11.glOrtho(0.0D, w, h, 0.0D, -1000.0D, 3000.0D);
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glLoadIdentity();
            GL11.glTranslatef(0.0F, 0.0F, -200.0F);

            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);

            if (!useItemFallback) {
                mc.getTextureManager().bindTexture(TextureMap.locationBlocksTexture);
                GL11.glDisable(GL11.GL_LIGHTING);
                int topColor = resolveBlockFaceTint(block, meta, 1);
                int sideColor = resolveBlockFaceTint(block, meta, 2);
                int botColor = resolveBlockFaceTint(block, meta, 0);
                drawIconTile(0, 0, 16, 16, top, topColor);
                drawIconTile(16, 0, 16, 16, side, sideColor);
                drawIconTile(32, 0, 16, 16, bottom, botColor);
            } else {
                RenderHelper.enableGUIStandardItemLighting();
                renderItem.zLevel = 100.0F;
                renderItem.renderItemAndEffectIntoGUI(mc.fontRenderer, mc.getTextureManager(), fallbackStack, 0, 0);
                renderItem.renderItemAndEffectIntoGUI(mc.fontRenderer, mc.getTextureManager(), fallbackStack, 16, 0);
                renderItem.renderItemAndEffectIntoGUI(mc.fontRenderer, mc.getTextureManager(), fallbackStack, 32, 0);
                renderItem.zLevel = 0.0F;
                RenderHelper.disableStandardItemLighting();
            }

            GL11.glFinish();
            blockFaceBuf.clear();
            GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, blockFaceBuf);
        } finally {
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glPopMatrix();
            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glPopMatrix();
            GL11.glPopAttrib();
            mc.getFramebuffer().bindFramebuffer(true);
        }

        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        boolean anyVisible = false;
        for (int y = 0; y < h; y++) {
            int srcY = h - 1 - y;
            for (int x = 0; x < w; x++) {
                int i = (srcY * w + x) * 4;
                int r = blockFaceBuf.get(i) & 0xFF;
                int g = blockFaceBuf.get(i + 1) & 0xFF;
                int b = blockFaceBuf.get(i + 2) & 0xFF;
                int a = blockFaceBuf.get(i + 3) & 0xFF;
                if (a > 10) anyVisible = true;
                img.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
            }
        }
        if (!anyVisible) return null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", bos);
        return bos.toByteArray();
    }

    private static void drawIconTile(int x, int y, int w, int h, IIcon icon, int rgb) {
        if (icon == null) return;
        float r = ((rgb >> 16) & 0xFF) / 255.0F;
        float g = ((rgb >> 8) & 0xFF) / 255.0F;
        float b = (rgb & 0xFF) / 255.0F;
        GL11.glColor4f(r, g, b, 1.0F);
        Tessellator tess = Tessellator.instance;
        tess.startDrawingQuads();
        tess.addVertexWithUV(x, y + h, 0, icon.getMinU(), icon.getMaxV());
        tess.addVertexWithUV(x + w, y + h, 0, icon.getMaxU(), icon.getMaxV());
        tess.addVertexWithUV(x + w, y, 0, icon.getMaxU(), icon.getMinV());
        tess.addVertexWithUV(x, y, 0, icon.getMinU(), icon.getMinV());
        tess.draw();
    }

    private static IIcon safeBlockIcon(Block block, int side, int meta) {
        try {
            return block.getIcon(side, meta);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int resolveBlockFaceTint(Block block, int meta, int side) {
        if (block == Blocks.grass) {
            return side == 1 ? 0x7CBD6B : 0xFFFFFF;
        }
        if (block.getMaterial() == Material.leaves || block == Blocks.vine || block == Blocks.waterlily) {
            return 0x5EA847;
        }
        if (block.getMaterial() == Material.water) {
            return 0x3F76E4;
        }
        try {
            int c = block.getRenderColor(meta) & 0xFFFFFF;
            return c == 0 ? 0xFFFFFF : c;
        } catch (Throwable ignored) {
            return 0xFFFFFF;
        }
    }

    private static Block resolveBlock(String regName) {
        if (regName == null || regName.isEmpty()) return null;
        int colon = regName.indexOf(':');
        if (colon > 0) {
            Block b = GameRegistry.findBlock(regName.substring(0, colon), regName.substring(colon + 1));
            if (b != null) return b;
        }
        Object obj = Block.blockRegistry.getObject(regName);
        return obj instanceof Block ? (Block) obj : null;
    }
}
