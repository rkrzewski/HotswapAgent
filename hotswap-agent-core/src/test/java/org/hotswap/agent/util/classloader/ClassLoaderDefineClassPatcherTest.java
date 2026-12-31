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
package org.hotswap.agent.util.classloader;

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtNewConstructor;
import org.hotswap.agent.plugin.hotswapper.HotswapperPlugin;
import org.hotswap.agent.plugin.jvm.AnonymousClassInfo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Created by bubnik on 29.10.13.
 */
public class ClassLoaderDefineClassPatcherTest {

    private static final String PLUGIN_PATH = PluginManager.PLUGIN_PACKAGE.replace('.', '/');

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    //    @Test
    public void testWithoutPatch() throws Exception {
        ClassLoader appClassLoader = new URLClassLoader(new URL[]{}, getClass().getClassLoader());

        assertEquals("Class created in parent classloader", getClass().getClassLoader(),
                appClassLoader.loadClass(AnonymousClassInfo.class.getName()).getClassLoader());
        ;
    }

    @Test
    public void testPatch() throws Exception {
        ClassLoader appClassLoader = new URLClassLoader(new URL[]{}, getClass().getClassLoader());

        assertEquals("Class created in parent classloader", getClass().getClassLoader(),
                appClassLoader.loadClass(AnonymousClassInfo.class.getName()).getClassLoader());

        new ClassLoaderDefineClassPatcher().patch(getClass().getClassLoader(), PluginManager.PLUGIN_PACKAGE.replace(".", "/"),
                appClassLoader, null);

        assertEquals("Class created in app classloader", appClassLoader,
                appClassLoader.loadClass(AnonymousClassInfo.class.getName()).getClassLoader());
        ;
    }

    @Test
    public void onlyClassesOfPluginPackagesAreCopied() throws Exception {
        ClassLoader from = getClass().getClassLoader();
        ClassLoader appClassLoader = new URLClassLoader(new URL[]{}, from);

        new ClassLoaderDefineClassPatcher().patch(from, PLUGIN_PATH, appClassLoader, null, Collections.singleton("jvm"));

        assertEquals(appClassLoader, appClassLoader.loadClass(AnonymousClassInfo.class.getName()).getClassLoader());
        assertEquals(from, appClassLoader.loadClass(HotswapperPlugin.class.getName()).getClassLoader());
    }

    @Test
    public void pluginPackageOfClass() {
        assertEquals("jvm", getPluginPackage("org.hotswap.agent.plugin.jvm.AnonymousClassInfo"));
        assertEquals("cxf", getPluginPackage("org.hotswap.agent.plugin.cxf.jaxrs.CxfJAXRSPlugin"));
        assertEquals("", getPluginPackage("org.hotswap.agent.plugin.Shared"));
        assertNull(getPluginPackage("org.hotswap.agent.config.PluginManager"));
    }

    /**
     * A plugin needs also the classes of the other plugins its classes refer to, directly or not.
     */
    @Test
    public void referencedPluginPackagesAreRequired() throws Exception {
        ClassPool classPool = new ClassPool();
        classPool.appendSystemPath();
        Path root = folder.getRoot().toPath();
        addClass(classPool, root, "testplugins.base.Base", null);
        addClass(classPool, root, "testplugins.shared.sub.Shared", "testplugins.base.Base");
        addClass(classPool, root, "testplugins.first.FirstPlugin", "testplugins.shared.sub.Shared");
        addClass(classPool, root, "testplugins.other.OtherPlugin", "testplugins.base.Base");
        // code inserted into a class of the application
        CtClass inserting = classPool.makeClass("testplugins.inserting.InsertingPlugin");
        inserting.addField(CtField.make("static String code = \"{ testplugins.other.OtherPlugin.call(); }\";", inserting));
        inserting.writeFile(root.toString());
        ClassLoader from = new URLClassLoader(new URL[]{ root.toUri().toURL() }, null);

        ClassLoaderDefineClassPatcher patcher = new ClassLoaderDefineClassPatcher();
        assertEquals(new HashSet<>(Arrays.asList("first", "shared", "base")),
                patcher.getRequiredPluginPackages(from, "testplugins", "first"));
        assertEquals(Collections.singleton("base"), patcher.getRequiredPluginPackages(from, "testplugins", "base"));
        assertEquals(new HashSet<>(Arrays.asList("inserting", "other", "base")),
                patcher.getRequiredPluginPackages(from, "testplugins", "inserting"));
        assertEquals(Collections.singleton("none"), patcher.getRequiredPluginPackages(from, "testplugins", "none"));
    }

    private static void addClass(ClassPool classPool, Path root, String name, String referenced) throws Exception {
        CtClass ctClass = classPool.makeClass(name);
        if (referenced != null) {
            ctClass.addConstructor(CtNewConstructor.make("public " + ctClass.getSimpleName() + "() { Class c = "
                    + referenced + ".class; }", ctClass));
        }
        ctClass.writeFile(root.toString());
    }

    @Test
    public void moduleClassLoaderIsPatchedOnDemand() throws Exception {
        ClassPool classPool = new ClassPool();
        classPool.appendSystemPath();
        CtClass ctClass = classPool.makeClass("org.jboss.modules.ModuleClassLoader", classPool.get(ClassLoader.class.getName()));
        ctClass.addConstructor(CtNewConstructor.make("public ModuleClassLoader() { super(null); }", ctClass));
        ctClass.writeFile(folder.getRoot().getPath());
        ClassLoader moduleClassLoader = (ClassLoader) new URLClassLoader(new URL[]{ folder.getRoot().toURI().toURL() }, null)
                .loadClass("org.jboss.modules.ModuleClassLoader").getDeclaredConstructor().newInstance();

        ClassLoaderDefineClassPatcher patcher = new ClassLoaderDefineClassPatcher();
        assertTrue(patcher.isPatchedOnDemand(moduleClassLoader));
        assertFalse(patcher.isPatchedOnDemand(new URLClassLoader(new URL[0])));
        assertFalse(patcher.isPatchedOnDemand(null));
    }

    private static String getPluginPackage(String className) {
        return ClassLoaderDefineClassPatcher.getPluginPackage(PLUGIN_PATH, className);
    }

}
