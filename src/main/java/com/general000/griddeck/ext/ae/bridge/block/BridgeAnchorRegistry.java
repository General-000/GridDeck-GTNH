package com.general000.griddeck.ext.ae.bridge.block;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry of loaded {@link TileAeBridge} instances in the world.
 */
public final class BridgeAnchorRegistry {

    private static final Map<String, TileAeBridge> ANCHORS = new ConcurrentHashMap<String, TileAeBridge>();

    private BridgeAnchorRegistry() {}

    public static void register(TileAeBridge tile) {
        if (tile == null) return;
        ANCHORS.put(tile.getBridgeId(), tile);
    }

    public static void unregister(TileAeBridge tile) {
        if (tile == null) return;
        ANCHORS.remove(tile.getBridgeId(), tile);
    }

    public static TileAeBridge get(String bridgeId) {
        if (bridgeId == null) return null;
        TileAeBridge te = ANCHORS.get(bridgeId);
        if (te != null && (te.isInvalid() || te.getWorldObj() == null)) {
            ANCHORS.remove(bridgeId, te);
            return null;
        }
        return te;
    }

    public static List<TileAeBridge> listAll() {
        List<TileAeBridge> out = new ArrayList<TileAeBridge>();
        for (TileAeBridge te : ANCHORS.values()) {
            if (te == null || te.isInvalid() || te.getWorldObj() == null) {
                if (te != null) ANCHORS.remove(te.getBridgeId(), te);
                continue;
            }
            out.add(te);
        }
        return Collections.unmodifiableList(out);
    }

    public static void clear() {
        ANCHORS.clear();
    }
}
