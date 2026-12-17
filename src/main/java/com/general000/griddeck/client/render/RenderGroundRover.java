package com.general000.griddeck.client.render;

import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;

import com.general000.griddeck.ext.vehicle.bridge.EntityGroundRover;
import com.general000.griddeck.ext.vehicle.model.DroneMode;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Procedural GL11 heavy industrial tracked rover renderer for {@link EntityGroundRover}.
 * Renders dual caterpillar treads, armored hull, twin headlights, rotating radar dish,
 * tier accent stripes (Amber Mk.I / Cyan-Gold Mk.II), and live mode LED.
 */
@SideOnly(Side.CLIENT)
public final class RenderGroundRover extends Render {

    @Override
    public void doRender(Entity entity, double x, double y, double z, float entityYaw, float partialTicks) {
        if (!(entity instanceof EntityGroundRover)) return;
        EntityGroundRover rover = (EntityGroundRover) entity;

        int modeCode = rover.getWatchedModeCode();
        int tier = rover.getWatchedTier();
        float radar = rover.radarAngle + partialTicks * 5.5F;

        GL11.glPushMatrix();
        GL11.glTranslated(x, y + 0.02D, z);
        GL11.glRotatef(-entityYaw, 0.0F, 1.0F, 0.0F);

        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glDisable(GL11.GL_LIGHTING);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

        // 1. Twin dark caterpillar treads (left & right along Z)
        drawBox(-0.56F, 0.00F, -0.62F, -0.34F, 0.28F, 0.62F, 0.11F, 0.14F, 0.20F, 1.0F);
        drawBox(0.34F, 0.00F, -0.62F, 0.56F, 0.28F, 0.62F, 0.11F, 0.14F, 0.20F, 1.0F);
        // Tread wheel hubs
        for (float wz : new float[] { -0.44F, 0.0F, 0.44F }) {
            drawBox(-0.58F, 0.06F, wz - 0.10F, -0.33F, 0.22F, wz + 0.10F, 0.30F, 0.36F, 0.46F, 1.0F);
            drawBox(0.33F, 0.06F, wz - 0.10F, 0.58F, 0.22F, wz + 0.10F, 0.30F, 0.36F, 0.46F, 1.0F);
        }

        // 2. Armored lower hull
        drawBox(-0.38F, 0.12F, -0.56F, 0.38F, 0.46F, 0.58F, 0.20F, 0.27F, 0.38F, 1.0F);

        // 3. Tier accent stripe (Amber for Mk.I, Cyan-Gold for Mk.II)
        if (tier >= 2) {
            drawBox(-0.40F, 0.42F, -0.54F, 0.40F, 0.49F, 0.56F, 0.14F, 0.82F, 0.93F, 1.0F);
        } else {
            drawBox(-0.40F, 0.42F, -0.54F, 0.40F, 0.49F, 0.56F, 0.95F, 0.62F, 0.07F, 1.0F);
        }

        // 4. Upper cab + windshield (+Z is forward!)
        drawBox(-0.30F, 0.49F, -0.36F, 0.30F, 0.78F, 0.32F, 0.28F, 0.36F, 0.47F, 1.0F);
        drawBox(-0.24F, 0.56F, 0.29F, 0.24F, 0.72F, 0.34F, 0.30F, 0.78F, 0.96F, 0.92F);

        // 5. Twin warm headlights on front bumper (+Z)
        drawBox(-0.28F, 0.28F, 0.56F, -0.14F, 0.38F, 0.61F, 1.0F, 0.95F, 0.55F, 1.0F);
        drawBox(0.14F, 0.28F, 0.56F, 0.28F, 0.38F, 0.61F, 1.0F, 0.95F, 0.55F, 1.0F);

        // 6. Mode status LED bar at rear (-Z)
        float lr = 0.13F, lg = 0.83F, lb = 0.93F;
        if (modeCode == DroneMode.DIRECT_DRIVE.code) {
            lr = 0.20F; lg = 0.95F; lb = 0.55F; // Bright green direct drive
        } else if (modeCode == DroneMode.MOVING.code || modeCode == DroneMode.PATROL.code) {
            lr = 0.35F; lg = 0.85F; lb = 0.98F; // Cyan autonomous drive
        } else if (modeCode == DroneMode.RETURNING.code || modeCode == DroneMode.EDGE_HOLD.code || modeCode == DroneMode.OBSTACLE_HOLD.code) {
            lr = 0.96F; lg = 0.68F; lb = 0.15F; // Amber hold / returning
        } else if (modeCode == DroneMode.LOW_BATTERY.code) {
            lr = 0.96F; lg = 0.28F; lb = 0.30F; // Red low battery
        }
        drawBox(-0.24F, 0.52F, -0.40F, 0.24F, 0.62F, -0.35F, lr, lg, lb, 1.0F);

        // 7. Rotating roof radar mast
        GL11.glPushMatrix();
        GL11.glTranslatef(0.0F, 0.78F, -0.12F);
        drawBox(-0.04F, 0.0F, -0.04F, 0.04F, 0.18F, 0.04F, 0.48F, 0.56F, 0.68F, 1.0F);
        GL11.glRotatef(radar, 0.0F, 1.0F, 0.0F);
        drawBox(-0.22F, 0.16F, -0.03F, 0.22F, 0.24F, 0.03F, tier >= 2 ? 0.98F : 0.88F, 0.82F, 0.24F, 1.0F);
        GL11.glPopMatrix();

        GL11.glDisable(GL11.GL_BLEND);
        GL11.glEnable(GL11.GL_LIGHTING);
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        GL11.glPopMatrix();
    }

    private static void drawBox(float x1, float y1, float z1, float x2, float y2, float z2,
        float r, float g, float b, float a) {
        GL11.glColor4f(r, g, b, a);
        Tessellator t = Tessellator.instance;
        t.startDrawingQuads();
        t.addVertex(x1, y2, z2); t.addVertex(x2, y2, z2); t.addVertex(x2, y2, z1); t.addVertex(x1, y2, z1);
        t.addVertex(x1, y1, z1); t.addVertex(x2, y1, z1); t.addVertex(x2, y1, z2); t.addVertex(x1, y1, z2);
        t.addVertex(x1, y1, z2); t.addVertex(x2, y1, z2); t.addVertex(x2, y2, z2); t.addVertex(x1, y2, z2);
        t.addVertex(x2, y1, z1); t.addVertex(x1, y1, z1); t.addVertex(x1, y2, z1); t.addVertex(x2, y2, z1);
        t.addVertex(x2, y1, z2); t.addVertex(x2, y1, z1); t.addVertex(x2, y2, z1); t.addVertex(x2, y2, z2);
        t.addVertex(x1, y1, z1); t.addVertex(x1, y1, z2); t.addVertex(x1, y2, z2); t.addVertex(x1, y2, z1);
        t.draw();
    }

    @Override
    protected ResourceLocation getEntityTexture(Entity entity) {
        return TextureMap.locationBlocksTexture;
    }
}
