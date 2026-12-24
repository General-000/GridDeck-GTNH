package com.general000.griddeck.core.session;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.net.ChannelAllocator;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TopicActivityListener;

import io.netty.channel.Channel;

/**
 * Manages active WebSocket sessions, topic subscriptions, per-session binary channels,
 * instant auth-token revocation teardown, and zero-subscriber hibernation callbacks.
 */
public final class SessionManager {

    private static final class ActivityRegistration {
        final String extId;
        final String fullPrefix;
        final TopicActivityListener listener;

        ActivityRegistration(String extId, String fullPrefix, TopicActivityListener listener) {
            this.extId = extId;
            this.fullPrefix = fullPrefix;
            this.listener = listener;
        }
    }

    private final CoreConfig config;
    private final AtomicLong idGen = new AtomicLong(0L);
    private final Map<String, ClientSession> sessionsById = new ConcurrentHashMap<String, ClientSession>();
    private final Map<Channel, ClientSession> sessionsByChannel = new ConcurrentHashMap<Channel, ClientSession>();
    private final Map<String, Set<String>> topicSubscribers = new ConcurrentHashMap<String, Set<String>>();
    private final CopyOnWriteArrayList<ActivityRegistration> activityListeners = new CopyOnWriteArrayList<ActivityRegistration>();
    private final Object topicLock = new Object();
    private volatile Consumer<String> onSessionRemovedListener;
    private volatile CoreScheduler.ExtensionFaultSink faultSink;

    public SessionManager(CoreConfig config) {
        this.config = config;
    }

    public void setOnSessionRemovedListener(Consumer<String> listener) {
        this.onSessionRemovedListener = listener;
    }

    public void setFaultSink(CoreScheduler.ExtensionFaultSink faultSink) {
        this.faultSink = faultSink;
    }

    public ClientSession createSession(Channel ch, String remoteIp) {
        String id = "s-" + idGen.incrementAndGet();
        ClientSession session = new ClientSession(id, ch, remoteIp, config.serverLimits.maxSubscriptionsPerSession);
        sessionsById.put(id, session);
        if (ch != null) {
            sessionsByChannel.put(ch, session);
        }
        return session;
    }

    public ClientSession getByChannel(Channel ch) {
        return ch == null ? null : sessionsByChannel.get(ch);
    }

    public ClientSession getById(String sessionId) {
        return sessionId == null ? null : sessionsById.get(sessionId);
    }

    public Collection<ClientSession> allSessions() {
        return Collections.unmodifiableCollection(sessionsById.values());
    }

    public int activeCount() {
        return sessionsById.size();
    }

    public int totalSubscriptions() {
        int total = 0;
        for (ClientSession s : sessionsById.values()) {
            total += s.subscriptionCount();
        }
        return total;
    }

    /**
     * Subscribes a session to {@code topic}. Returns assigned binary Channel (>0) if {@code wantBinary} is true,
     * 0 if text-only, or -1 if the session hit {@code maxSubscriptionsPerSession}.
     */
    public int subscribe(ClientSession session, String extId, String topic, String subTopic, boolean wantBinary) {
        if (session == null || topic == null || topic.isEmpty()) {
            return -1;
        }
        boolean already = session.getSubscriptions().contains(topic);
        if (!already && session.subscriptionCount() >= config.serverLimits.maxSubscriptionsPerSession) {
            return -1;
        }
        int binaryCh = 0;
        if (wantBinary) {
            ChannelAllocator.Binding binding = session.getChannelAllocator().allocate(extId, topic, subTopic);
            if (binding == null) {
                return -1;
            }
            binaryCh = binding.channelId;
        }
        boolean becameActive = false;
        synchronized (topicLock) {
            if (session.addSubscription(topic)) {
                Set<String> set = topicSubscribers.computeIfAbsent(topic, k -> ConcurrentHashMap.newKeySet());
                int before = set.size();
                set.add(session.sessionId);
                if (before == 0 && !set.isEmpty()) {
                    becameActive = true;
                }
            }
        }
        if (becameActive) {
            fireActivity(topic, 1, true);
        }
        return binaryCh;
    }

    public void unsubscribe(ClientSession session, String topic) {
        if (session == null || topic == null) {
            return;
        }
        boolean becameIdle = false;
        synchronized (topicLock) {
            if (session.removeSubscription(topic)) {
                Set<String> set = topicSubscribers.get(topic);
                if (set != null && set.remove(session.sessionId) && set.isEmpty()) {
                    topicSubscribers.remove(topic, set);
                    becameIdle = true;
                }
            }
        }
        if (becameIdle) {
            fireActivity(topic, 0, false);
        }
    }

    public void removeSession(Channel ch) {
        ClientSession session = ch == null ? null : sessionsByChannel.remove(ch);
        if (session != null) {
            removeSession(session);
        }
    }

    public void removeSession(ClientSession session) {
        if (session == null) {
            return;
        }
        sessionsById.remove(session.sessionId);
        if (session.nettyChannel != null) {
            sessionsByChannel.remove(session.nettyChannel);
        }
        List<String> topics = new ArrayList<String>(session.getSubscriptions());
        for (String topic : topics) {
            unsubscribe(session, topic);
        }
        session.getChannelAllocator().releaseAll();
        Consumer<String> listener = onSessionRemovedListener;
        if (listener != null) {
            try {
                listener.accept(session.sessionId);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
    }

    /**
     * Immediately closes and removes all active WebSocket sessions authenticated with any of {@code authTokens}.
     */
    public int closeByAuthTokens(Set<String> authTokens) {
        if (authTokens == null || authTokens.isEmpty()) {
            return 0;
        }
        int closed = 0;
        for (ClientSession s : new ArrayList<ClientSession>(sessionsById.values())) {
            String tok = s.getAuthToken();
            if (tok != null && authTokens.contains(tok)) {
                removeSession(s);
                s.close();
                closed++;
            }
        }
        return closed;
    }

    public void cleanupForExtension(String extId) {
        String prefix = "ext." + extId + ":";
        for (ClientSession session : sessionsById.values()) {
            List<String> topics = new ArrayList<String>(session.getSubscriptions());
            for (String topic : topics) {
                if (topic.startsWith(prefix)) {
                    unsubscribe(session, topic);
                }
            }
            session.getChannelAllocator().releaseAllForExtension(extId);
        }
        for (ActivityRegistration reg : activityListeners) {
            if (extId.equals(reg.extId)) {
                activityListeners.remove(reg);
            }
        }
    }

    public void registerTopicActivityListener(String extId, String subTopicPrefix, TopicActivityListener listener) {
        if (listener == null) {
            return;
        }
        String fullPrefix = "ext." + extId + ":" + (subTopicPrefix == null ? "" : subTopicPrefix);
        activityListeners.add(new ActivityRegistration(extId, fullPrefix, listener));
    }

    public List<ClientSession> getSubscriberSessions(String fullTopic) {
        Set<String> ids = topicSubscribers.get(fullTopic);
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<ClientSession> out = new ArrayList<ClientSession>(ids.size());
        for (String id : ids) {
            ClientSession s = sessionsById.get(id);
            if (s != null && s.isOpen()) {
                out.add(s);
            }
        }
        return out;
    }

    public void broadcastTextToAllAuthenticated(String json) {
        int limit = config.serverLimits.maxBytesPerSecPerSession;
        for (ClientSession s : sessionsById.values()) {
            if (s.isAuthenticated() && s.isOpen()) {
                s.sendText(json, false, limit);
            }
        }
    }

    public void closeAll() {
        for (ClientSession s : new ArrayList<ClientSession>(sessionsById.values())) {
            removeSession(s);
            s.close();
        }
        topicSubscribers.clear();
    }

    public SessionQuery scopedQuery(final String extId) {
        final String prefix = "ext." + extId + ":";
        return new SessionQuery() {
            @Override
            public int activeSessionCount() {
                return activeCount();
            }

            @Override
            public boolean isSessionConnected(String sessionId) {
                ClientSession s = getById(sessionId);
                return s != null && s.isOpen();
            }

            @Override
            public String getUsername(String sessionId) {
                ClientSession s = getById(sessionId);
                return s != null ? s.getUsername() : null;
            }

            @Override
            public boolean isOp(String sessionId) {
                ClientSession s = getById(sessionId);
                return s != null && s.isOp();
            }

            @Override
            public boolean isGuest(String sessionId) {
                ClientSession s = getById(sessionId);
                return s != null && s.isGuest();
            }

            @Override
            public String getRole(String sessionId) {
                ClientSession s = getById(sessionId);
                return s != null ? s.getRole() : "OWNER";
            }

            @Override
            public String getGuestOwner(String sessionId) {
                ClientSession s = getById(sessionId);
                return s != null ? s.getGuestOwner() : "";
            }

            @Override
            public Collection<String> getSubscribers(String subTopic) {
                Set<String> ids = topicSubscribers.get(prefix + subTopic);
                return ids == null ? Collections.<String>emptyList() : Collections.unmodifiableSet(ids);
            }
        };
    }

    private void fireActivity(String fullTopic, int count, boolean active) {
        int colon = fullTopic.indexOf(':');
        String subTopic = colon >= 0 ? fullTopic.substring(colon + 1) : fullTopic;
        for (ActivityRegistration reg : activityListeners) {
            if (fullTopic.startsWith(reg.fullPrefix)) {
                try {
                    reg.listener.onTopicActivityChanged(subTopic, count, active);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    CoreScheduler.ExtensionFaultSink sink = faultSink;
                    if (sink != null) {
                        sink.onExtensionException(reg.extId, "topicActivity:" + subTopic, t);
                    }
                }
            }
        }
    }
}
