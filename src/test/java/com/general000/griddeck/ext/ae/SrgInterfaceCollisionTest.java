package com.general000.griddeck.ext.ae;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Guards against Minecraft 1.7.10 SRG reobfuscation {@link AbstractMethodError} traps (GD-08):
 * when a custom GridDeck interface implemented by a {@code TileEntity} or {@code Entity} subclass
 * declares a method whose MCP name collides with a Minecraft superclass method (e.g. {@code TileEntity#getWorldObj}),
 * {@code reobfJar} remaps the Minecraft class method to SRG ({@code func_145831_w}) while leaving the
 * custom interface method unmapped, causing {@link AbstractMethodError} at runtime on obfuscated servers.
 *
 * <p>Reads compiled JVM classfile bytecode directly from classpath resources so {@code compileOnly}
 * dependencies (such as AE2 API types in signatures) never cause {@link NoClassDefFoundError}.
 */
public class SrgInterfaceCollisionTest {

    private static final int ACC_ABSTRACT = 0x0400;
    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_SYNTHETIC = 0x1000;
    private static final int ACC_BRIDGE = 0x0040;

    @Test
    public void aeNetworkAnchorMustNotCollideWithTileEntityAndTileAeBridgeMustDeclareAll() throws Exception {
        Map<String, Integer> ifaceMethods = readClassMethods(
            "com/general000/griddeck/ext/ae/bridge/block/AeNetworkAnchor");
        Map<String, Integer> tileEntityMethods = readClassMethods(
            "net/minecraft/tileentity/TileEntity");
        Map<String, Integer> tileAeBridgeMethods = readClassMethods(
            "com/general000/griddeck/ext/ae/bridge/block/TileAeBridge");

        assertTrue("AeNetworkAnchor must declare getAnchorWorld()",
            ifaceMethods.containsKey("getAnchorWorld()Lnet/minecraft/world/World;"));
        assertNoCollision("AeNetworkAnchor", ifaceMethods, "TileEntity", tileEntityMethods);
        assertConcreteDeclaresAll("TileAeBridge", Collections.singletonList(tileAeBridgeMethods),
            "AeNetworkAnchor", ifaceMethods);
    }

    @Test
    public void vehicleEntityInterfaceMustNotCollideWithEntityAndConcreteVehiclesMustDeclareAll() throws Exception {
        Map<String, Integer> ifaceMethods = readClassMethods(
            "com/general000/griddeck/ext/vehicle/bridge/GridDeckVehicleEntity");
        Map<String, Integer> mcEntityMethods = readClassMethods(
            "net/minecraft/entity/Entity");
        Map<String, Integer> baseVehicleMethods = readClassMethods(
            "com/general000/griddeck/ext/vehicle/bridge/AbstractGridDeckVehicle");
        Map<String, Integer> scoutDroneMethods = readClassMethods(
            "com/general000/griddeck/ext/vehicle/bridge/EntityScoutDrone");
        Map<String, Integer> groundRoverMethods = readClassMethods(
            "com/general000/griddeck/ext/vehicle/bridge/EntityGroundRover");

        assertNoCollision("GridDeckVehicleEntity", ifaceMethods, "Entity", mcEntityMethods);
        assertConcreteDeclaresAll("EntityScoutDrone",
            java.util.Arrays.asList(scoutDroneMethods, baseVehicleMethods),
            "GridDeckVehicleEntity", ifaceMethods);
        assertConcreteDeclaresAll("EntityGroundRover",
            java.util.Arrays.asList(groundRoverMethods, baseVehicleMethods),
            "GridDeckVehicleEntity", ifaceMethods);
    }

    private static void assertNoCollision(String ifaceName, Map<String, Integer> ifaceMethods,
        String mcClassName, Map<String, Integer> mcMethods) {
        Set<String> mcNonStatic = new HashSet<String>();
        for (Map.Entry<String, Integer> e : mcMethods.entrySet()) {
            int acc = e.getValue().intValue();
            if ((acc & (ACC_STATIC | ACC_SYNTHETIC | ACC_BRIDGE)) == 0 && !e.getKey().startsWith("<")) {
                mcNonStatic.add(e.getKey());
            }
        }
        for (Map.Entry<String, Integer> e : ifaceMethods.entrySet()) {
            int acc = e.getValue().intValue();
            if ((acc & (ACC_STATIC | ACC_SYNTHETIC)) != 0 || e.getKey().startsWith("<")) continue;
            assertFalse(
                ifaceName + "#" + e.getKey() + " collides with " + mcClassName
                    + " and will cause AbstractMethodError after 1.7.10 SRG reobfJar!",
                mcNonStatic.contains(e.getKey()));
        }
    }

    private static void assertConcreteDeclaresAll(String concreteName,
        java.util.List<Map<String, Integer>> hierarchyMethodMaps,
        String ifaceName, Map<String, Integer> ifaceMethods) {
        for (Map.Entry<String, Integer> e : ifaceMethods.entrySet()) {
            int acc = e.getValue().intValue();
            if ((acc & (ACC_STATIC | ACC_SYNTHETIC)) != 0 || e.getKey().startsWith("<")) continue;
            if ((acc & ACC_ABSTRACT) == 0) {
                // default interface method
                continue;
            }
            boolean implemented = false;
            for (Map<String, Integer> clsMethods : hierarchyMethodMaps) {
                Integer implAcc = clsMethods.get(e.getKey());
                if (implAcc != null && !Modifier.isAbstract(implAcc.intValue())) {
                    implemented = true;
                    break;
                }
            }
            assertTrue(
                concreteName + " hierarchy must explicitly implement " + ifaceName + "#" + e.getKey()
                    + " (cannot rely on inheriting a Minecraft superclass method across SRG reobf)",
                implemented);
        }
    }

    /**
     * Minimal JVM classfile (JVMS §4.1) reader returning {@code name + descriptor -> accessFlags}
     * without triggering class loading of referenced compileOnly types.
     */
    private static Map<String, Integer> readClassMethods(String internalName) throws IOException {
        String resource = internalName + ".class";
        InputStream in = SrgInterfaceCollisionTest.class.getClassLoader().getResourceAsStream(resource);
        assertNotNull("Classfile resource not found on classpath: " + resource, in);
        DataInputStream dis = new DataInputStream(in);
        try {
            int magic = dis.readInt();
            assertTrue("Invalid JVM class magic in " + resource, magic == 0xCAFEBABE);
            dis.readUnsignedShort(); // minor
            dis.readUnsignedShort(); // major

            int cpCount = dis.readUnsignedShort();
            String[] utf8 = new String[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = dis.readUnsignedByte();
                switch (tag) {
                    case 1: // UTF8
                        utf8[i] = dis.readUTF();
                        break;
                    case 3: // Integer
                    case 4: // Float
                    case 9: // Fieldref
                    case 10: // Methodref
                    case 11: // InterfaceMethodref
                    case 12: // NameAndType
                    case 17: // Dynamic
                    case 18: // InvokeDynamic
                        dis.skipBytes(4);
                        break;
                    case 5: // Long
                    case 6: // Double
                        dis.skipBytes(8);
                        i++; // occupies two slots
                        break;
                    case 7: // Class
                    case 8: // String
                    case 16: // MethodType
                    case 19: // Module
                    case 20: // Package
                        dis.skipBytes(2);
                        break;
                    case 15: // MethodHandle
                        dis.skipBytes(3);
                        break;
                    default:
                        throw new IOException("Unsupported constant pool tag " + tag + " in " + resource);
                }
            }

            dis.readUnsignedShort(); // access_flags
            dis.readUnsignedShort(); // this_class
            dis.readUnsignedShort(); // super_class

            int interfacesCount = dis.readUnsignedShort();
            dis.skipBytes(interfacesCount * 2);

            int fieldsCount = dis.readUnsignedShort();
            for (int f = 0; f < fieldsCount; f++) {
                dis.skipBytes(6); // access, name, desc
                skipAttributes(dis);
            }

            int methodsCount = dis.readUnsignedShort();
            Map<String, Integer> methods = new HashMap<String, Integer>();
            for (int m = 0; m < methodsCount; m++) {
                int acc = dis.readUnsignedShort();
                int nameIdx = dis.readUnsignedShort();
                int descIdx = dis.readUnsignedShort();
                skipAttributes(dis);
                methods.put(utf8[nameIdx] + utf8[descIdx], Integer.valueOf(acc));
            }
            return methods;
        } finally {
            dis.close();
        }
    }

    private static void skipAttributes(DataInputStream dis) throws IOException {
        int attrCount = dis.readUnsignedShort();
        for (int a = 0; a < attrCount; a++) {
            dis.readUnsignedShort(); // attr name
            int len = dis.readInt();
            dis.skipBytes(len);
        }
    }
}
