/*
 * Copyright 2013-2026 the HotswapAgent authors.
 *
 * This file is part of HotswapAgent.
 *
 * HotswapAgent is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 2 of the License, or (at your
 * option) any later version.
 *
 * HotswapAgent is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with HotswapAgent. If not, see http://www.gnu.org/licenses/.
 */
package org.hotswap.agent.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.hotswap.agent.command.Scheduler;
import org.junit.Test;

public class ClosedClassLoaderCollectorTest {

    private final List<Integer> scheduled = new ArrayList<>();
    private final Scheduler scheduler = (Scheduler) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class[] { Scheduler.class }, (proxy, method, args) -> {
                scheduled.add((Integer) args[1]);
                return null;
            });

    @Test
    public void stopsWhenClassLoaderIsCollected() {
        ClosedClassLoaderCollector collector = new ClosedClassLoaderCollector(scheduler);
        collector.closed(new ClassLoader() { });
        assertEquals(Collections.singletonList(1000), scheduled);
        collector.executeCommand();
        assertEquals(Collections.singletonList(1000), scheduled);
    }

    @Test
    public void retriesWhileClassLoaderIsInUse() {
        ClosedClassLoaderCollector collector = new ClosedClassLoaderCollector(scheduler, () -> { });
        ClassLoader classLoader = new ClassLoader() { };
        collector.closed(classLoader);
        for (int i = 0; i < 7; i++) {
            collector.executeCommand();
        }
        assertNotNull(classLoader);
        assertEquals(Arrays.asList(1000, 1000, 1000, 2000, 5000, 15000, 60000), scheduled);
    }
}
