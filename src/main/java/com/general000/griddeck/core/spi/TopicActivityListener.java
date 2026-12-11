package com.general000.griddeck.core.spi;

/**
 * Callback fired when subscriber count for a topic transitions between 0 and >=1 (zero-subscriber hibernation).
 */
public interface TopicActivityListener {

    void onTopicActivityChanged(String subTopic, int subscriberCount, boolean active);
}
