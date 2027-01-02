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
package org.hotswap.agent.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.hotswap.agent.annotation.Init;
import org.hotswap.agent.annotation.Plugin;
import org.hotswap.agent.command.impl.SchedulerImpl;
import org.hotswap.agent.util.HaClassFileTransformer;
import org.hotswap.agent.util.HotswapTransformer;
import org.hotswap.agent.util.RedefinedClassRegistry;
import org.hotswap.agent.watch.WatchEventListener;
import org.hotswap.agent.watch.Watcher;
import org.hotswap.agent.watch.WatcherFactory;
import org.junit.Test;

public class PluginManagerHotswapTest {

    static class A {
    }

    static class B {
    }

    @Test
    public void rejectedClassIsRemovedFromReloadMap() throws Exception {
        final List<List<Class<?>>> redefined = new ArrayList<>();
        Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Instrumentation.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("redefineClasses")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    List<Class<?>> classes = new ArrayList<>();
                    for (ClassDefinition definition : (ClassDefinition[]) args[0]) {
                        classes.add(definition.getDefinitionClass());
                    }
                    redefined.add(classes);
                    if (classes.contains(A.class)) {
                        throw new UnsupportedOperationException("class redefinition failed: attempted to add a method");
                    }
                    return null;
                });
        PluginManager pluginManager = newPluginManager(instrumentation);

        Map<Class<?>, byte[]> reloadMap = new HashMap<>();
        reloadMap.put(A.class, new byte[0]);
        try {
            pluginManager.hotswap(reloadMap);
            fail("redefinition of A should fail");
        } catch (IllegalStateException expected) {
            // expected
        }
        assertTrue("rejected class stays in reload map", reloadMap.isEmpty());

        reloadMap.put(B.class, new byte[0]);
        pluginManager.hotswap(reloadMap);

        assertEquals(2, redefined.size());
        assertEquals(Collections.<Class<?>>singletonList(B.class), redefined.get(1));
        assertTrue(reloadMap.isEmpty());
    }

    /**
     * Only a successful redefinition is recorded. The JVM passes the new bytecode to the transformer before it rejects
     * it, so a class whose redefinition failed is forgotten and its class file is reloaded at the next rewrite, also
     * with the bytecode recorded before (issue #747).
     */
    @Test
    public void onlySuccessfulRedefinitionIsRecorded() throws Exception {
        final PluginManager[] holder = new PluginManager[1];
        final byte[] rejected = {2};
        Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Instrumentation.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("redefineClasses")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    ClassDefinition definition = ((ClassDefinition[]) args[0])[0];
                    holder[0].getHotswapTransformer().getRedefinedClasses().forget(definition.getDefinitionClass());
                    if (Arrays.equals(definition.getDefinitionClassFile(), rejected)) {
                        throw new UnsupportedOperationException("class redefinition failed: attempted to add a method");
                    }
                    return null;
                });
        PluginManager pluginManager = newPluginManager(instrumentation);
        holder[0] = pluginManager;
        RedefinedClassRegistry registry = pluginManager.getHotswapTransformer().getRedefinedClasses();
        registry.setEnabled(true);
        byte[] bytecode = {1};

        pluginManager.hotswap(new HashMap<>(Collections.<Class<?>, byte[]>singletonMap(A.class, bytecode)));
        assertTrue(registry.isCurrent(A.class, bytecode));

        try {
            pluginManager.hotswap(new HashMap<>(Collections.<Class<?>, byte[]>singletonMap(A.class, rejected)));
            fail("redefinition of A should fail");
        } catch (IllegalStateException expected) {
            // expected
        }

        assertFalse(registry.isCurrent(A.class, rejected));
        assertFalse(registry.isCurrent(A.class, bytecode));
    }

    @Test
    public void bytecodeRejectedWithErrorIsNotRecorded() throws Exception {
        Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Instrumentation.class}, (proxy, method, args) -> {
                    throw new VerifyError("Bad type on operand stack");
                });
        PluginManager pluginManager = newPluginManager(instrumentation);
        RedefinedClassRegistry registry = pluginManager.getHotswapTransformer().getRedefinedClasses();
        registry.setEnabled(true);
        byte[] bytecode = {1};

        try {
            pluginManager.hotswap(new HashMap<>(Collections.<Class<?>, byte[]>singletonMap(A.class, bytecode)));
            fail("redefinition of A should fail");
        } catch (VerifyError expected) {
            // expected
        }

        assertFalse(registry.isCurrent(A.class, bytecode));
    }

    @Test
    public void emptyReloadMapIsNotRedefined() throws Exception {
        Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Instrumentation.class}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });

        newPluginManager(instrumentation).hotswap(new HashMap<>());
    }

    /**
     * Modules of an application are unloaded in parallel. Loading one of them again, or a class in it, must not
     * initialize it after it was unloaded.
     */
    @Test
    public void discardedClassLoaderIsNotInitializedAgain() throws Exception {
        PluginManager pluginManager = newPluginManager(null);
        pluginManager.watcher = new WatcherFactory().getWatcher();
        ClassLoader classLoader = new ClassLoader(null) { };
        pluginManager.classLoaderConfigurations.put(classLoader, new PluginConfiguration(classLoader));

        pluginManager.discardClassLoader(classLoader);
        pluginManager.initClassLoader(classLoader);

        assertTrue(pluginManager.isDiscarded(classLoader));
        assertFalse(pluginManager.classLoaderConfigurations.containsKey(classLoader));
        assertNull(pluginManager.getPluginRegistry().initializePlugin("test.Plugin", classLoader));
        assertFalse(pluginManager.isDiscarded(getClass().getClassLoader()));
    }

    /**
     * Code inserted into the classes of an application asks isPluginDisabled() before it calls the plugin. It may still be
     * executed after the plugins were removed, by a thread of the application which has not stopped yet.
     */
    @Test
    public void insertedCodeDoesNotCallPluginOfDiscardedClassLoader() throws Exception {
        PluginManager pluginManager = newPluginManager(null);
        pluginManager.watcher = new WatcherFactory().getWatcher();
        ClassLoader classLoader = new ClassLoader(null) { };
        pluginManager.classLoaderConfigurations.put(classLoader, new PluginConfiguration(classLoader));
        String plugin = DiscardingPlugin.class.getName();
        assertFalse(pluginManager.isPluginDisabled(plugin, classLoader));

        pluginManager.discardClassLoader(classLoader);

        assertTrue(pluginManager.isPluginDisabled(plugin, classLoader));
    }

    /**
     * A debugger redefines all classes of a name, also those of an undeployed application which is still in memory. Plugins
     * must not see them, they would be initialized in its class loader again.
     */
    @Test
    public void classOfDiscardedClassLoaderIsNotTransformed() throws Exception {
        // the transformer uses the singleton
        PluginManager pluginManager = PluginManager.getInstance();
        Watcher watcher = pluginManager.watcher;
        pluginManager.watcher = new WatcherFactory().getWatcher();
        List<Class<?>> transformed = new ArrayList<>();
        HaClassFileTransformer transformer = new HaClassFileTransformer() {
            @Override
            public boolean isForRedefinitionOnly() {
                return false;
            }

            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                transformed.add(classBeingRedefined);
                return classfileBuffer;
            }
        };
        HotswapTransformer hotswapTransformer = pluginManager.getHotswapTransformer();
        // registered for all class loaders, as the static methods of a plugin are
        hotswapTransformer.registerTransformer(null, "test.Discarded", transformer);
        try {
            ClassLoader classLoader = new ClassLoader(null) { };
            pluginManager.discardClassLoader(classLoader);

            assertNull(hotswapTransformer.transform(classLoader, "test/Discarded", A.class, null, new byte[1]));
            assertNull(hotswapTransformer.transform(classLoader, "test/Discarded", null, null, new byte[1]));
            assertTrue(transformed.isEmpty());
        } finally {
            hotswapTransformer.removeTransformer("test.Discarded", transformer);
            pluginManager.watcher = watcher;
        }
    }

    /**
     * The configuration refers to the class loader and would keep it in memory.
     */
    @Test
    public void classLoaderDiscardedDuringItsInitializationIsNotKept() throws Exception {
        PluginManager pluginManager = newPluginManager(null);
        pluginManager.watcher = new WatcherFactory().getWatcher();
        ClassLoader classLoader = new ClassLoader(null) { };
        List<ClassLoader> initialized = new ArrayList<>();
        pluginManager.registerClassLoaderInitListener(initialized::add);
        initialized.clear();
        ReentrantLock lock = pluginManager.getInitClassLoaderLock();
        Thread thread = new Thread(() -> pluginManager.initClassLoader(classLoader));

        lock.lock();
        try {
            thread.start();
            for (int i = 0; i < 1000 && !lock.hasQueuedThread(thread); i++) {
                Thread.sleep(10);
            }
            assertTrue(lock.hasQueuedThread(thread));
            pluginManager.discardClassLoader(classLoader);
        } finally {
            lock.unlock();
        }
        thread.join(10000);

        assertFalse(thread.isAlive());
        assertFalse(pluginManager.classLoaderConfigurations.containsKey(classLoader));
        assertTrue(initialized.isEmpty());
    }

    /**
     * The same while a plugin is being initialized: nothing it registered may stay, before or after the class loader was
     * discarded.
     */
    @Test
    public void pluginOfClassLoaderDiscardedDuringItsInitializationIsNotKept() throws Exception {
        PluginManager pluginManager = newPluginManager(null);
        RecordingWatcher watcher = new RecordingWatcher();
        pluginManager.watcher = watcher;
        PluginRegistry registry = pluginManager.getPluginRegistry();
        registry.registeredPlugins.put(DiscardingPlugin.class, Collections.synchronizedMap(new HashMap<>()));
        ClassLoader classLoader = new ClassLoader(null) { };
        pluginManager.classLoaderConfigurations.put(classLoader, new PluginConfiguration(classLoader));

        assertNull(registry.initializePlugin(DiscardingPlugin.class.getName(), classLoader));

        assertTrue(pluginManager.isDiscarded(classLoader));
        assertTrue(registry.registeredPlugins.get(DiscardingPlugin.class).isEmpty());
        assertTrue(watcher.listeners.isEmpty());
        assertFalse(pluginManager.classLoaderConfigurations.containsKey(classLoader));
    }

    @Plugin(name = "Discarding", testedVersions = {})
    public static class DiscardingPlugin {
        @Init
        public void init(PluginManager pluginManager, ClassLoader classLoader) {
            // as if another thread did it
            pluginManager.discardClassLoader(classLoader);
            pluginManager.getWatcher().addEventListener(classLoader, (URL) null, event -> { });
        }
    }

    private static class RecordingWatcher implements Watcher {
        final List<ClassLoader> listeners = new ArrayList<>();

        @Override
        public void addEventListener(ClassLoader classLoader, URI pathPrefix, WatchEventListener listener) {
            listeners.add(classLoader);
        }

        @Override
        public void addEventListener(ClassLoader classLoader, URL pathPrefix, WatchEventListener listener) {
            listeners.add(classLoader);
        }

        @Override
        public void closeClassLoader(ClassLoader classLoader) {
            listeners.remove(classLoader);
        }

        @Override
        public void run() {
        }

        @Override
        public void stop() {
        }
    }

    private static PluginManager newPluginManager(Instrumentation instrumentation) throws Exception {
        Constructor<PluginManager> constructor = PluginManager.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        PluginManager pluginManager = constructor.newInstance();
        Field field = PluginManager.class.getDeclaredField("instrumentation");
        field.setAccessible(true);
        field.set(pluginManager, instrumentation);
        field = PluginManager.class.getDeclaredField("scheduler");
        field.setAccessible(true);
        field.set(pluginManager, new SchedulerImpl(false));
        return pluginManager;
    }
}
