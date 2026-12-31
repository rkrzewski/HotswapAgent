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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.URISyntaxException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

public class RedefinedCopiesTest {

    private static final byte[] OLD = { 1 };
    private static final byte[] NEW = { 2 };

    private final Set<ClassLoader> closed = new HashSet<>();
    private final Map<Class<?>, Integer> counts = new HashMap<>();
    private final RedefinedCopies copies = new RedefinedCopies(closed::contains, clazz -> counts.getOrDefault(clazz, 0));

    private Class<?> first;
    private Class<?> second;
    private Class<?> firstSub;
    private Class<?> secondSub;

    @Before
    public void loadCopies() throws Exception {
        first = new CopyClassLoader().loadClass(Copy.class.getName());
        second = new CopyClassLoader().loadClass(Copy.class.getName());
        firstSub = first.getClassLoader().loadClass(SubCopy.class.getName());
        secondSub = second.getClassLoader().loadClass(SubCopy.class.getName());
    }

    @Test
    public void classInOneClassLoaderIsNotRedefinedAgain() {
        redefine(first, NEW);
        assertTrue(copies.finished().isEmpty());
    }

    @Test
    public void onlyCopyOfOpenClassLoaderIsRedefinedAgain() {
        closed.add(second.getClassLoader());
        redefine(first, NEW);
        redefine(second, NEW);
        Map<Class<?>, byte[]> result = copies.finished();
        assertEquals(Collections.singleton(first), result.keySet());
        assertArrayEquals(NEW, result.get(first));
        assertTrue("the redefinition is forgotten", copies.finished().isEmpty());
    }

    @Test
    public void subclassIsLeftToTheJvm() {
        closed.add(second.getClassLoader());
        // the JVM transforms subclasses of a redefined class too
        redefine(firstSub, OLD);
        redefine(first, NEW);
        redefine(secondSub, OLD);
        redefine(second, NEW);
        assertEquals(Collections.singleton(first), copies.finished().keySet());

        redefine(firstSub, NEW);
        redefine(secondSub, NEW);
        assertEquals(Collections.singleton(firstSub), copies.finished().keySet());
    }

    @Test
    public void copiesOfClosedClassLoadersAreNotRedefinedAgain() {
        closed.add(first.getClassLoader());
        closed.add(second.getClassLoader());
        redefine(first, NEW);
        redefine(second, NEW);
        assertTrue(copies.finished().isEmpty());
    }

    @Test
    public void redefinitionByTheAgentIsIgnored() {
        copies.agentRedefinitionStarted();
        redefine(first, NEW);
        redefine(second, NEW);
        copies.agentRedefinitionFinished();
        assertTrue(copies.finished().isEmpty());
    }

    @Test
    public void rejectedRedefinitionIsIgnored() {
        closed.add(second.getClassLoader());
        // the JVM transforms the classes, but does not redefine them
        copies.redefining(first, OLD);
        copies.redefining(second, OLD);
        redefine(Copy.class, NEW);
        assertTrue(copies.finished().isEmpty());
    }

    private void redefine(Class<?> clazz, byte[] bytecode) {
        copies.redefining(clazz, bytecode);
        counts.merge(clazz, 1, Integer::sum);
    }

    public static class Copy {
    }

    public static class SubCopy extends Copy {
    }

    private static class CopyClassLoader extends ClassLoader {
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(Copy.class.getName()) && !name.equals(SubCopy.class.getName())) {
                return super.loadClass(name, resolve);
            }
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                return loaded;
            }
            try {
                byte[] bytecode = IOUtils.toByteArray(Copy.class
                        .getResource(name.substring(name.lastIndexOf('.') + 1) + ".class").toURI());
                return defineClass(name, bytecode, 0, bytecode.length);
            } catch (URISyntaxException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }
}
