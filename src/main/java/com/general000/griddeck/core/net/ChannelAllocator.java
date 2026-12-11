package com.general000.griddeck.core.net;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-session uint16 binary channel allocator.
 * Channel 0 is reserved for Core control. Channels 1..maxChannels are allocated per session,
 * isolated per session (never shared across sessions), and recycled on unsubscribe or disconnect.
 */
public final class ChannelAllocator {

    public static final class Binding {
        public final int channelId;
        public final String extId;
        public final String topic;
        public final String subTopic;
        private int seq;

        Binding(int channelId, String extId, String topic, String subTopic) {
            this.channelId = channelId;
            this.extId = extId;
            this.topic = topic;
            this.subTopic = subTopic;
            this.seq = 0;
        }

        public synchronized int nextSeq() {
            seq++;
            return seq;
        }
    }

    private final int maxChannels;
    private final BitSet used = new BitSet();
    private final Map<String, Binding> byTopic = new HashMap<String, Binding>();
    private final Map<Integer, Binding> byChannel = new HashMap<Integer, Binding>();

    public ChannelAllocator(int maxChannels) {
        this.maxChannels = Math.max(1, Math.min(65535, maxChannels));
    }

    public synchronized Binding allocate(String extId, String topic, String subTopic) {
        Binding existing = byTopic.get(topic);
        if (existing != null) {
            return existing;
        }
        int id = used.nextClearBit(1);
        if (id > maxChannels) {
            return null;
        }
        used.set(id);
        Binding b = new Binding(id, extId, topic, subTopic);
        byTopic.put(topic, b);
        byChannel.put(Integer.valueOf(id), b);
        return b;
    }

    public synchronized Binding getByChannel(int channelId) {
        return byChannel.get(Integer.valueOf(channelId));
    }

    public synchronized Binding getByTopic(String topic) {
        return byTopic.get(topic);
    }

    public synchronized void releaseTopic(String topic) {
        Binding b = byTopic.remove(topic);
        if (b != null) {
            byChannel.remove(Integer.valueOf(b.channelId));
            used.clear(b.channelId);
        }
    }

    public synchronized void releaseAllForExtension(String extId) {
        if (extId == null) {
            return;
        }
        java.util.Iterator<Map.Entry<String, Binding>> it = byTopic.entrySet().iterator();
        while (it.hasNext()) {
            Binding b = it.next().getValue();
            if (extId.equals(b.extId)) {
                it.remove();
                byChannel.remove(Integer.valueOf(b.channelId));
                used.clear(b.channelId);
            }
        }
    }

    public synchronized void releaseAll() {
        byTopic.clear();
        byChannel.clear();
        used.clear();
    }

    public synchronized int activeCount() {
        return byTopic.size();
    }
}
