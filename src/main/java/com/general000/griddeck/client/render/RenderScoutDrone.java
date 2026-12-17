package com.general000.griddeck.client.render;

import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;

import com.general000.griddeck.ext.vehicle.bridge.EntityScoutDrone;
import com.general000.griddeck.ext.vehicle.model.DroneMode;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Procedural GL11 industrial quad-rotor renderer for {@link EntityScoutDrone}.
 * Shader-friendly, zero external OBJ dependencies, displays spinning rotors, tier chassis accent,
 * and real-time flight mode LED indicator.
 */
@SideOnly(Side.CLIENT)
public final class RenderScoutDrone extends Render {

    @Override
    public void doRender(Entity entity, double x, double y, double z, float entityYaw, float partialTicks) {
        if (!(entity instanceof EntityScoutDrone)) return;
        EntityScoutDrone drone = (EntityScoutDrone) entity;

        int modeCode = drone.getWatchedModeCode();
        int tier = drone.getWatchedTier();
        float bob = (float) Math.sin((drone.ticksExisted + partialTicks) * 0.14D) * 0.06F;
        float spin = drone.rotorAngle + partialTicks * 24.0F;

        GL11.glPushMatrix();
        GL11.glTranslated(x, y + 0.28D + bob, z);
        GL11.glRotatef(-entityYaw, 0.0F, 1.0F, 0.0F);

        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glDisable(GL11.GL_LIGHTING);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

        // 1. Central dark-steel fuselage
        drawBox(-0.22F, -0.10F, -0.22F, 0.22F, 0.10F, 0.22F, 0.14F, 0.20F, 0.29F, 1.0F);
        // Top tier accent plate (Cyan for Mk.I, Magenta for Mk.II)
        if (tier >= 2) {
            drawBox(-0.16F, 0.10F, -0.16F, 0.16F, 0.14F, 0.16F, 0.88F, 0.45F, 0.96F, 1.0F);
        } else {
            drawBox(-0.16F, 0.10F, -0.16F, 0.16F, 0.14F, 0.16F, 0.13F, 0.82F, 0.93F, 1.0F);
        }

        // 2. Status core LED (front + underside)
        float lr = 0.13F, lg = 0.83F, lb = 0.93F; // Cyan idle
        if (modeCode == DroneMode.MOVING.code || modeCode == DroneMode.PATROL.code) {
            lr = 0.20F; lg = 0.85F; lb = 0.56F; // Emerald active flight
        } else if (modeCode == DroneMode.RETURNING.code || modeCode == DroneMode.EDGE_HOLD.code) {
            lr = 0.96F; lg = 0.68F; lb = 0.15F; // Amber returning / edge hold
        } else if (modeCode == DroneMode.LOW_BATTERY.code) {
            lr = 0.96F; lg = 0.28F; lb = 0.30F; // Red low battery
        }
        drawBox(-0.08F, -0.05F, 0.20F, 0.08F, 0.05F, 0.26F, lr, lg, lb, 1.0F);
        drawBox(-0.09F, -0.13F, -0.09F, 0.09F, -0.10F, 0.09F, lr, lg, lb, 0.95F);

        // 3. Four diagonal rotor arms + spinning blades
        float[][] corners = new float[][] {
            { 0.34F, 0.34F }, { -0.34F, 0.34F }, { 0.34F, -0.34F }, { -0.34F, -0.34F }
        };
        for (int i = 0; i < corners.length; i++) {
            float cx = corners[i][0];
            float cz = corners[i][1];
            // Diagonal arm
            GL11.glPushMatrix();
            GL11.glRotatef(45.0F + i * 90.0F, 0.0F, 1.0F, 0.0F);
            drawBox(0.14F, -0.03F, -0.035F, 0.48F, 0.03F, 0.035F, 0.22F, 0.30F, 0.42F, 1.0F);
            GL11.glPopMatrix();

            // Rotor hub + spinning blade
            GL11.glPushMatrix();
            GL11.glTranslatef(cx, 0.07F, cz);
            drawBox(-0.045F, -0.05F, -0.045F, 0.045F, 0.04F, 0.045F, 0.38F, 0.47F, 0.58F, 1.0F);
            GL11.glRotatef(spin * ((i % 2 == 0) ? 1.0F : -1.0F), 0.0F, 1.0F, 0.0F);
            drawBox(-0.19F, 0.025F, -0.024F, 0.19F, 0.042F, 0.024F, 0.78F, 0.87F, 0.96F, 0.85F);
            drawBox(-0.024F, 0.025F, -0.19F, 0.024F, 0.042F, 0.19F, 0.78F, 0.87F, 0.96F, 0.85F);
            GL11.glPopMatrix();
        }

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
        // Top (+Y)
        t.addVertex(x1, y2, z2); t.addVertex(x2, y2, z2); t.addVertex(x2, y2, z1); t.addVertex(x1, y2, z1);
        // Bottom (-Y)
        t.addVertex(x1, y1, z1); t.addVertex(x2, y1, z1); t.addVertex(x2, y1, z2); t.addVertex(x1, y1, z2);
        // South (+Z)
        t.addVertex(x1, y1, z2); t.addVertex(x2, y1, z2); t.addVertex(x2, y2, z2); t.addVertex(x1, y2, z2);
        // North (-Z)
        t.addVertex(x2, y1, z1); t.addVertex(x1, y1, z1); t.addVertex(x1, y2, z1); t.addVertex(x2, y2, z1);
        // East (+X)
        t.addVertex(x2, y1, z2); t.addVertex(x2, y1, z1); t.addVertex(x2, y2, z1); t.addVertex(x2, y2, z2);
        // West (-X)
        t.addVertex(x1, y1, z1); t.addVertex(x1, y1, z2); t.addVertex(x1, y2, z2); t.addVertex(x1, y2, z1);
        t.draw();
    }

    @Override
    protected ResourceLocation getEntityTexture(Entity entity) {
        return TextureMap.locationBlocksTexture;
    }
}
