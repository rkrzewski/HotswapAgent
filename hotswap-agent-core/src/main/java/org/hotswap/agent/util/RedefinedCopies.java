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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import org.hotswap.agent.logging.AgentLogger;

/**
 * Classes with several loaded copies, redefined by someone else than the agent, e.g. a debugger.
 * <p>
 * A debugger redefines all classes of a name, also those of an undeployed application which was not garbage collected
 * yet. The enhanced redefinition of JetBrains Runtime 21 and 25 (JBR-10953) then puts the new version of each copy in place of the
 * classes of that name in all class loaders. Only the copy redefined as the last one works, existing instances of the
 * others fail with errors like "IllegalAccessError: class A tried to access private field A.x" or "Can not set field A.b
 * to B". The copies of open class loaders have to be redefined once more, after those of the closed ones.
 */
public class RedefinedCopies {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(RedefinedCopies.class);

    // set in a thread in which the agent redefines classes
    private final ThreadLocal<Boolean> agentRedefinition = new ThreadLocal<>();

    // set in a thread in which the agent redefines the copies once more
    private final ThreadLocal<Boolean> repeating = new ThreadLocal<>();

    // classes of the redefinition in progress, guarded by this
    private final Map<Class<?>, Redefinition> redefinitions = new LinkedHashMap<>();

    private final Predicate<ClassLoader> closed;
    private final ToIntFunction<Class<?>> redefinitionCounter;

    /**
     * @param closed tells if a class loader belongs to an undeployed application
     */
    public RedefinedCopies(Predicate<ClassLoader> closed) {
        this(closed, RedefinitionCounter::get);
    }

    RedefinedCopies(Predicate<ClassLoader> closed, ToIntFunction<Class<?>> redefinitionCounter) {
        this.closed = closed;
        this.redefinitionCounter = redefinitionCounter;
    }

    public void agentRedefinitionStarted() {
        agentRedefinition.set(true);
    }

    public void agentRedefinitionFinished() {
        agentRedefinition.remove();
    }

    /**
     * Run the redefinition of the classes returned by {@link #finished()}.
     */
    public void repeat(Runnable redefinition) {
        repeating.set(true);
        try {
            redefinition.run();
        } finally {
            repeating.remove();
        }
    }

    /**
     * @return true if the classes redefined by this thread are defined with this bytecode already
     */
    public boolean isRepeating() {
        return repeating.get() != null;
    }

    /**
     * The JVM passes a class being redefined to the transformer.
     *
     * @param bytecode the new bytecode, already transformed by the plugins
     */
    public void redefining(Class<?> clazz, byte[] bytecode) {
        if (agentRedefinition.get() == null && clazz.getClassLoader() != null && bytecode != null) {
            Redefinition redefinition = new Redefinition(bytecode, redefinitionCounter.applyAsInt(clazz));
            // now, the JVM may return classes of another class loader after the redefinition
            addSuperTypes(clazz, redefinition.superTypes);
            synchronized (this) {
                redefinitions.put(clazz, redefinition);
            }
        }
    }

    /**
     * A redefinition has finished.
     *
     * @return classes to redefine once more with their bytecode, empty if no class was redefined in several class loaders
     */
    public synchronized Map<Class<?>, byte[]> finished() {
        Map<String, List<Class<?>>> copies = new LinkedHashMap<>();
        redefinitions.forEach((clazz, redefinition) -> {
            if (redefinition.isDone(redefinitionCounter.applyAsInt(clazz))) {
                copies.computeIfAbsent(clazz.getName(), name -> new ArrayList<>()).add(clazz);
            }
        });

        Map<Class<?>, byte[]> result = new LinkedHashMap<>();
        List<String> openInMore = new ArrayList<>();
        copies.forEach((name, classes) -> {
            if (classes.size() > 1) {
                int open = 0;
                for (Class<?> clazz : classes) {
                    if (!closed.test(clazz.getClassLoader())) {
                        Redefinition redefinition = redefinitions.get(clazz);
                        // the JVM redefines loaded subclasses with their superclass, it rejects them in the same call
                        if (Collections.disjoint(redefinition.superTypes, copies.keySet())) {
                            result.put(clazz, redefinition.bytecode);
                        }
                        open++;
                    }
                }
                if (open > 1) {
                    openInMore.add(name);
                }
            }
        });
        if (!openInMore.isEmpty()) {
            LOGGER.warning("Classes {} are loaded by several class loaders in use, e.g. of several applications. The JVM can "
                    + "redefine them correctly in one of them only, redeploy the other applications if they fail.", openInMore);
        }
        redefinitions.clear();
        return result;
    }

    private static void addSuperTypes(Class<?> clazz, Set<String> superTypes) {
        Class<?> superclass = clazz.getSuperclass();
        if (superclass != null && superTypes.add(superclass.getName())) {
            addSuperTypes(superclass, superTypes);
        }
        for (Class<?> superInterface : clazz.getInterfaces()) {
            if (superTypes.add(superInterface.getName())) {
                addSuperTypes(superInterface, superTypes);
            }
        }
    }

    private static class Redefinition {
        final byte[] bytecode;
        final int count;
        final Set<String> superTypes = new HashSet<>();

        Redefinition(byte[] bytecode, int count) {
            this.bytecode = bytecode;
            this.count = count;
        }

        // false if the JVM rejected it, the end of such a redefinition is not reported
        boolean isDone(int currentCount) {
            return count == RedefinitionCounter.UNKNOWN || currentCount > count;
        }
    }
}
