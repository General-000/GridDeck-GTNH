package com.general000.griddeck.core;

import static org.junit.Assert.*;

import org.junit.Test;

import com.general000.griddeck.core.net.ChannelAllocator;

public class ChannelAllocatorTest {

    @Test
    public void allocatesFromOneRecyclesAndEnforcesLimit() {
        ChannelAllocator alloc = new ChannelAllocator(2);
        ChannelAllocator.Binding b1 = alloc.allocate("ae", "ext.ae:t1", "t1");
        ChannelAllocator.Binding b2 = alloc.allocate("rts", "ext.rts:t2", "t2");
        assertNotNull(b1);
        assertNotNull(b2);
        assertEquals(1, b1.channelId);
        assertEquals(2, b2.channelId);
        assertNull("Should fail when maxChannels reached", alloc.allocate("ae", "ext.ae:t3", "t3"));

        alloc.releaseTopic("ext.ae:t1");
        ChannelAllocator.Binding b3 = alloc.allocate("ae", "ext.ae:t3", "t3");
        assertNotNull(b3);
        assertEquals(1, b3.channelId);

        alloc.releaseAllForExtension("rts");
        assertNull(alloc.getByChannel(2));
        assertEquals(1, alloc.activeCount());
    }
}
