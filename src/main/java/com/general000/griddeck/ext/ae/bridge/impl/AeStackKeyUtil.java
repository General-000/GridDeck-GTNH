package com.general000.griddeck.ext.ae.bridge.impl;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.common.util.ForgeDirection;
import net.minecraftforge.oredict.OreDictionary;

import com.general000.griddeck.core.util.CoreCryptoUtil;
import com.general000.griddeck.core.util.ExtReflectUtil;
import com.general000.griddeck.ext.ae.service.AeGuard;

import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAETagCompound;
import cpw.mods.fml.common.registry.GameRegistry;

/**
 * Shared AE2 stack key, registry name, and canonical NBT digest utility caged inside {@code ext/ae/bridge/}.
 *
 * <p>Replaces colliding 32-bit {@link NBTTagCompound#hashCode()} suffixes with deterministic, key-sorted
 * canonical truncated SHA-256 digests ({@link CoreCryptoUtil#sha256Short(byte[])}) cached per immutable
 * {@link IAETagCompound} instance.</p>
 */
public final class AeStackKeyUtil {

    private static final Pattern MC_COLOR = Pattern.compile("\u00A7[0-9A-FK-ORa-fk-or]");
    private static final int MAX_NBT_CACHE_SIZE = 8192;
    private static final int MAX_NBT_DEPTH = 64;

    private static final ConcurrentHashMap<Object, String> NBT_HASH_CACHE = new ConcurrentHashMap<Object, String>();

    private AeStackKeyUtil() {}

    /**
     * Returns {@code "#<20-hex-sha256>"} if {@code stack} carries non-empty NBT, or {@code ""} otherwise.
     */
    public static String nbtSuffix(IAEStack<?> stack) {
        if (stack == null || !stack.hasTagCompound()) {
            return "";
        }
        Object rawTag = stack.getTagCompound();
        if (rawTag == null) {
            return "";
        }
        String digest = hashNbtTag(rawTag);
        return digest.isEmpty() ? "" : ("#" + digest);
    }

    /**
     * Returns {@code "#<20-hex-sha256>"} if {@code stack} carries non-empty NBT, or {@code ""} otherwise.
     */
    public static String nbtSuffix(ItemStack stack) {
        if (stack == null || !stack.hasTagCompound()) {
            return "";
        }
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null) {
            return "";
        }
        String digest = computeCanonicalNbtDigest(tag);
        return digest.isEmpty() ? "" : ("#" + digest);
    }

    /**
     * Computes (and caches for immutable AE2 {@link IAETagCompound} instances) a deterministic
     * canonical truncated SHA-256 hex digest for an NBT compound.
     */
    public static String hashNbtTag(Object rawTag) {
        if (rawTag == null) {
            return "";
        }
        if (rawTag instanceof IAETagCompound) {
            String cached = NBT_HASH_CACHE.get(rawTag);
            if (cached != null) {
                return cached;
            }
            NBTTagCompound nbt = null;
            if (rawTag instanceof NBTTagCompound) {
                nbt = (NBTTagCompound) rawTag;
            } else {
                try {
                    nbt = ((IAETagCompound) rawTag).getNBTTagCompoundCopy();
                } catch (Throwable t) {
                    AeGuard.warnOnce("nbt.copy", "IAETagCompound.getNBTTagCompoundCopy failed", t);
                }
            }
            String digest = nbt != null ? computeCanonicalNbtDigest(nbt) : CoreCryptoUtil.sha256Short(String.valueOf(rawTag));
            if (NBT_HASH_CACHE.size() >= MAX_NBT_CACHE_SIZE) {
                NBT_HASH_CACHE.clear();
            }
            NBT_HASH_CACHE.put(rawTag, digest);
            return digest;
        }
        if (rawTag instanceof NBTTagCompound) {
            return computeCanonicalNbtDigest((NBTTagCompound) rawTag);
        }
        try {
            Method m = ExtReflectUtil.findMethod(rawTag.getClass(), "getNBTTagCompoundCopy");
            if (m != null) {
                Object copy = m.invoke(rawTag);
                if (copy instanceof NBTTagCompound) {
                    return computeCanonicalNbtDigest((NBTTagCompound) copy);
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("nbt.reflect.copy", "Reflective getNBTTagCompoundCopy failed", t);
        }
        return CoreCryptoUtil.sha256Short(String.valueOf(rawTag));
    }

    /**
     * Computes a deterministic, key-order-independent truncated SHA-256 hex digest of {@code compound}.
     */
    public static String computeCanonicalNbtDigest(NBTTagCompound compound) {
        if (compound == null) {
            return "";
        }
        Collection<?> rawKeys = compound.func_150296_c();
        if (rawKeys == null || rawKeys.isEmpty()) {
            return "";
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        DataOutputStream dos = new DataOutputStream(baos);
        try {
            writeCanonicalCompound(compound, dos, 0);
            dos.flush();
            return CoreCryptoUtil.sha256Short(baos.toByteArray());
        } catch (Throwable t) {
            AeGuard.warnOnce("nbt.canonical", "Canonical NBT serialization failed", t);
            return CoreCryptoUtil.sha256Short(String.valueOf(compound));
        }
    }

    private static void writeCanonicalCompound(NBTTagCompound compound, DataOutputStream dos, int depth)
        throws IOException {
        dos.writeByte(10);
        if (compound == null || depth > MAX_NBT_DEPTH) {
            dos.writeInt(0);
            return;
        }
        Collection<?> rawKeys = compound.func_150296_c();
        if (rawKeys == null || rawKeys.isEmpty()) {
            dos.writeInt(0);
            return;
        }
        List<String> keyList = new ArrayList<String>(rawKeys.size());
        for (Object k : rawKeys) {
            if (k != null) {
                keyList.add(String.valueOf(k));
            }
        }
        String[] sortedKeys = keyList.toArray(new String[keyList.size()]);
        Arrays.sort(sortedKeys);
        dos.writeInt(sortedKeys.length);
        for (int i = 0; i < sortedKeys.length; i++) {
            String k = sortedKeys[i];
            NBTBase base = compound.getTag(k);
            if (base == null) {
                continue;
            }
            byte id = base.getId();
            dos.writeByte(id);
            dos.writeUTF(k);
            switch (id) {
                case 1: // TAG_Byte
                    dos.writeByte(compound.getByte(k));
                    break;
                case 2: // TAG_Short
                    dos.writeShort(compound.getShort(k));
                    break;
                case 3: // TAG_Int
                    dos.writeInt(compound.getInteger(k));
                    break;
                case 4: // TAG_Long
                    dos.writeLong(compound.getLong(k));
                    break;
                case 5: // TAG_Float
                    dos.writeInt(Float.floatToIntBits(compound.getFloat(k)));
                    break;
                case 6: // TAG_Double
                    dos.writeLong(Double.doubleToLongBits(compound.getDouble(k)));
                    break;
                case 7: // TAG_Byte_Array
                    byte[] ba = compound.getByteArray(k);
                    dos.writeInt(ba.length);
                    dos.write(ba);
                    break;
                case 8: // TAG_String
                    dos.writeUTF(compound.getString(k));
                    break;
                case 9: // TAG_List
                    writeCanonicalList((NBTTagList) base, dos, depth + 1);
                    break;
                case 10: // TAG_Compound
                    writeCanonicalCompound(compound.getCompoundTag(k), dos, depth + 1);
                    break;
                case 11: // TAG_Int_Array
                    int[] ia = compound.getIntArray(k);
                    dos.writeInt(ia.length);
                    for (int j = 0; j < ia.length; j++) {
                        dos.writeInt(ia[j]);
                    }
                    break;
                default:
                    dos.writeUTF(String.valueOf(base));
                    break;
            }
        }
    }

    private static void writeCanonicalList(NBTTagList list, DataOutputStream dos, int depth) throws IOException {
        dos.writeByte(9);
        if (list == null || list.tagCount() == 0 || depth > MAX_NBT_DEPTH) {
            dos.writeInt(0);
            return;
        }
        Field fList = ExtReflectUtil.findFieldAny(NBTTagList.class, "tagList", "field_74747_a");
        if (fList != null) {
            try {
                Object raw = fList.get(list);
                if (raw instanceof List) {
                    List<?> items = (List<?>) raw;
                    dos.writeInt(items.size());
                    for (int i = 0; i < items.size(); i++) {
                        Object el = items.get(i);
                        if (el instanceof NBTTagCompound) {
                            writeCanonicalCompound((NBTTagCompound) el, dos, depth + 1);
                        } else if (el instanceof NBTTagList) {
                            writeCanonicalList((NBTTagList) el, dos, depth + 1);
                        } else if (el instanceof NBTBase) {
                            NBTTagCompound wrap = new NBTTagCompound();
                            wrap.setTag("v", ((NBTBase) el).copy());
                            writeCanonicalCompound(wrap, dos, depth + 1);
                        } else {
                            dos.writeByte(0);
                        }
                    }
                    return;
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("nbt.list.field", "NBTTagList.tagList reflection failed", t);
            }
        }
        // Fallback: compress 1-entry wrapper (NBTTagList elements are ordered)
        NBTTagCompound wrap = new NBTTagCompound();
        wrap.setTag("l", list.copy());
        byte[] compressed = CompressedStreamTools.compress(wrap);
        dos.writeInt(-1);
        dos.writeInt(compressed.length);
        dos.write(compressed);
    }

    public static String buildStackKey(IAEStack<?> stack, String typeId, String regName, int meta, boolean isFluid) {
        String suffix = nbtSuffix(stack);
        if (isFluid) {
            return "fluid:" + regName + suffix;
        }
        return typeId + ":" + regName + "@" + meta + suffix;
    }

    public static String buildItemKey(IAEItemStack st) {
        if (st == null) {
            return "item:unknown:item@0";
        }
        ItemStack is = st.getItemStack();
        String reg = (is != null && is.getItem() != null) ? getItemRegistryName(is.getItem()) : "unknown:item";
        int meta = is != null ? is.getItemDamage() : 0;
        return "item:" + reg + "@" + meta + nbtSuffix(st);
    }

    public static String buildFluidKey(IAEFluidStack st) {
        if (st == null || st.getFluid() == null) {
            return "fluid:unknown";
        }
        return "fluid:" + st.getFluid().getName() + nbtSuffix(st);
    }

    public static String buildIconKey(ItemStack is) {
        if (is == null || is.getItem() == null) {
            return "item:unknown:item@0";
        }
        int meta = is.getItemDamage() == OreDictionary.WILDCARD_VALUE ? 0 : is.getItemDamage();
        return "item:" + getItemRegistryName(is.getItem()) + "@" + meta;
    }

    public static String normalizeTypeId(String raw) {
        if (raw == null) return "item";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("item")) return "item";
        if (lower.contains("fluid")) return "fluid";
        if (lower.contains("essentia")) return "essentia";
        return lower;
    }

    public static String friendlyTypeName(String id, String fallback) {
        if ("item".equals(id)) return "物品";
        if ("fluid".equals(id)) return "流体";
        if ("essentia".equals(id)) return "源质";
        return (fallback != null && !fallback.isEmpty()) ? fallback : id;
    }

    public static String getItemRegistryName(Item item) {
        if (item == null) {
            return "unknown:item";
        }
        try {
            GameRegistry.UniqueIdentifier uid = GameRegistry.findUniqueIdentifierFor(item);
            if (uid != null) {
                return uid.modId + ":" + uid.name;
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("item.uid", "GameRegistry.findUniqueIdentifierFor failed", t);
        }
        String name = Item.itemRegistry.getNameForObject(item);
        return name != null ? name : "unknown:item";
    }

    public static int extractPartSide(Object host) {
        if (host == null) {
            return -1;
        }
        try {
            Method m = ExtReflectUtil.findMethod(host.getClass(), "getSide");
            if (m != null) {
                Object side = m.invoke(host);
                if (side instanceof ForgeDirection) {
                    return ((ForgeDirection) side).ordinal();
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce("part.side", "Part host getSide() failed", t);
        }
        return -1;
    }

    public static String stripColor(String s) {
        return s == null ? "" : MC_COLOR.matcher(s).replaceAll("");
    }

    public static String safeString(String s) {
        return s == null ? "" : s;
    }
}
