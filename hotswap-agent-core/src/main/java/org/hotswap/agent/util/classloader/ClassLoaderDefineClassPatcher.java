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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.hotswap.agent.javassist.CannotCompileException;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.LoaderClassPath;
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.javassist.bytecode.ConstPool;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.util.scanner.ClassPathScanner;
import org.hotswap.agent.util.scanner.Scanner;
import org.hotswap.agent.util.scanner.ScannerVisitor;

/**
 * Classloader patch which will redefine each patch via Javassist in the target classloader.
 * <p/>
 * Note that the class will typically be already accessible by parent classloader, but if it
 * is loaded from parent classloader, it does not have access to other child classloader classes.
 * <p/>
 * Redefine will work only if the class was not loaded by the child classloader. This may not be used
 * for Plugin class itself, because some target library classes may be enhanced by plugin reference
 * (e.g. to set some initialized property). Although the class resides in parent classloader it cannot
 * be redefined in child classloader with other definition - the classloader already knows about this class.
 * This is the reason, why plugin class cannot be executed in child classloader.
 *
 * @author Jiri Bubnik
 */
public class ClassLoaderDefineClassPatcher {

    private static AgentLogger LOGGER = AgentLogger.getLogger(ClassLoaderDefineClassPatcher.class);

    private static Map<String, List<byte[]>> pluginClassCache = new HashMap<>();

    // plugin path -> name of a plugin package -> names of the plugin packages its classes refer to
    private static final Map<String, Map<String, Set<String>>> pluginPackageReferences = new HashMap<>();

    /**
     * Patch the classloader.
     *
     * @param classLoaderFrom  classloader to load classes from
     * @param pluginPath             path to copy
     * @param classLoaderTo    classloader to copy classes to
     * @param protectionDomain required protection in target classloader
     */
    public void patch(final ClassLoader classLoaderFrom, final String pluginPath,
                      final ClassLoader classLoaderTo, final ProtectionDomain protectionDomain) {
        patch(classLoaderFrom, pluginPath, classLoaderTo, protectionDomain, className -> true);
    }

    /**
     * Patch the classloader with classes of some plugin packages only.
     *
     * @param classLoaderFrom  classloader to load classes from
     * @param pluginPath       path to copy
     * @param classLoaderTo    classloader to copy classes to
     * @param protectionDomain required protection in target classloader
     * @param pluginPackages   names of the packages directly in pluginPath, copied with their subpackages
     */
    public void patch(final ClassLoader classLoaderFrom, final String pluginPath, final ClassLoader classLoaderTo,
                      final ProtectionDomain protectionDomain, final Set<String> pluginPackages) {
        patch(classLoaderFrom, pluginPath, classLoaderTo, protectionDomain,
                className -> pluginPackages.contains(getPluginPackage(pluginPath, className)));
    }

    private void patch(final ClassLoader classLoaderFrom, final String pluginPath, final ClassLoader classLoaderTo,
                       final ProtectionDomain protectionDomain, final Predicate<String> classNameFilter) {

        List<byte[]> cache = getPluginCache(classLoaderFrom, pluginPath);

        if (cache != null) {

            final ClassPool cp = new ClassPool();
            // the agent loader is null if the agent is on the boot class path (#635)
            ClassLoader agentClassLoader = getClass().getClassLoader();
            cp.appendClassPath(new LoaderClassPath(agentClassLoader != null
                    ? agentClassLoader : ClassLoader.getSystemClassLoader()));
            Set<String> loadedClasses = new HashSet<>();
            String packagePrefix = pluginPath.replace('/', '.');

            for (byte[] pluginBytes: cache) {
                CtClass pluginClass = null;
                try {
                    if (!classNameFilter.test(readClassFile(pluginBytes).getName())) {
                        continue;
                    }
                    // force to load class in classLoaderFrom (it may not yet be loaded) and if the classLoaderTo
                    // is a parent of classLoaderFrom, after definition in classLoaderTo will classLoaderFrom return
                    // class from parent classloader instead own definition (hence change of behaviour).
                    InputStream is = new ByteArrayInputStream(pluginBytes);
                    pluginClass = cp.makeClass(is, false);
                    try {
                        // not classLoaderFrom.loadClass(), it is null for the bootstrap loader
                        Class.forName(pluginClass.getName(), false, classLoaderFrom);
                    } catch (NoClassDefFoundError e) {
                        LOGGER.trace("Skipping class loading {} in classloader {} - " +
                                "class has probably unresolvable dependency.", pluginClass.getName(), classLoaderTo);
                    }
                    // and load the class in classLoaderTo as well. Now the class is defined in BOTH classloaders.
                    transferTo(pluginClass, packagePrefix, classLoaderTo, protectionDomain, loadedClasses);
                } catch (CannotCompileException e) {
                    LOGGER.trace("Skipping class definition {} in app classloader {} - " +
                            "class is probably already defined.", pluginClass.getName(), classLoaderTo);
                } catch (NoClassDefFoundError e) {
                    LOGGER.trace("Skipping class definition {} in app classloader {} - " +
                            "class has probably unresolvable dependency.", pluginClass.getName(), classLoaderTo);
                } catch (Throwable e) {
                    LOGGER.trace("Skipping class definition app classloader {} - " +
                            "unknown error.", e, classLoaderTo);
                }
            }
        }

        LOGGER.debug("Classloader {} patched with plugin classes from agent classloader {}.", classLoaderTo, classLoaderFrom);

    }

    /**
     * Returns the plugin package of a class: the name of the package directly in pluginPath the class belongs to, e.g.
     * "cxf" for org.hotswap.agent.plugin.cxf.jaxrs.CxfJAXRSPlugin.
     *
     * @param pluginPath path of the plugins
     * @param className  name of the class
     * @return the name, empty for a class directly in pluginPath, or null for a class outside of it
     */
    public static String getPluginPackage(String pluginPath, String className) {
        String prefix = pluginPath.replace('/', '.') + ".";
        if (!className.startsWith(prefix)) {
            return null;
        }
        int end = className.indexOf('.', prefix.length());
        return end < 0 ? "" : className.substring(prefix.length(), end);
    }

    /**
     * Returns the plugin package and the ones its classes refer to, directly or not, e.g. the classes shared by the CDI
     * plugins for one of them. Class names in string constants count too.
     *
     * @param classLoaderFrom classloader to load classes from
     * @param pluginPath      path of the plugins
     * @param pluginPackage   name of the package, see {@link #getPluginPackage}
     * @return names of the packages, only the given one if there are no classes in it
     */
    public Set<String> getRequiredPluginPackages(ClassLoader classLoaderFrom, String pluginPath, String pluginPackage) {
        Map<String, Set<String>> references = getPluginPackageReferences(classLoaderFrom, pluginPath);
        Set<String> required = new HashSet<>();
        Deque<String> toVisit = new ArrayDeque<>();
        toVisit.add(pluginPackage);
        while (!toVisit.isEmpty()) {
            String visited = toVisit.remove();
            if (required.add(visited)) {
                toVisit.addAll(references.getOrDefault(visited, Collections.emptySet()));
            }
        }
        return required;
    }

    private Map<String, Set<String>> getPluginPackageReferences(ClassLoader classLoaderFrom, String pluginPath) {
        List<byte[]> cache = getPluginCache(classLoaderFrom, pluginPath);
        synchronized (pluginPackageReferences) {
            Map<String, Set<String>> references = pluginPackageReferences.get(pluginPath);
            if (references == null) {
                references = new HashMap<>();
                for (byte[] pluginBytes : cache) {
                    try {
                        ClassFile classFile = readClassFile(pluginBytes);
                        Set<String> packages = references.computeIfAbsent(
                                getPluginPackage(pluginPath, classFile.getName()), name -> new HashSet<>());
                        for (String referenced : classFile.getConstPool().getClassNames()) {
                            // array types are "[Lorg/hotswap/...;"
                            String name = referenced.replaceFirst("^\\[+L", "").replace('/', '.');
                            String referencedPackage = getPluginPackage(pluginPath, name);
                            if (referencedPackage != null) {
                                packages.add(referencedPackage);
                            }
                        }
                        addPackagesInStrings(classFile.getConstPool(), pluginPath, packages);
                    } catch (IOException e) {
                        LOGGER.error("Unable to read a plugin class", e);
                    }
                }
                pluginPackageReferences.put(pluginPath, references);
            }
            return references;
        }
    }

    // plugins refer to classes also by name, in the code they insert into other classes
    private static void addPackagesInStrings(ConstPool constPool, String pluginPath, Set<String> packages) {
        Pattern className = Pattern.compile(Pattern.quote(pluginPath.replace('/', '.')) + "\\.([\\w.$]+)");
        for (int i = 1; i < constPool.getSize(); i++) {
            if (constPool.getTag(i) == ConstPool.CONST_String) {
                Matcher matcher = className.matcher(constPool.getStringInfo(i));
                while (matcher.find()) {
                    String referencedPackage = getPluginPackage(pluginPath, matcher.group());
                    if (referencedPackage != null && !referencedPackage.isEmpty()) {
                        packages.add(referencedPackage);
                    }
                }
            }
        }
    }

    private static ClassFile readClassFile(byte[] bytes) throws IOException {
        return new ClassFile(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    private void transferTo(CtClass pluginClass, String pluginPath, ClassLoader classLoaderTo,
                            ProtectionDomain protectionDomain, Set<String> loadedClasses) throws CannotCompileException {
        // if the class is already loaded, skip it
        if (loadedClasses.contains(pluginClass.getName()) || pluginClass.isFrozen() ||
                !pluginClass.getName().startsWith(pluginPath)) {
            return;
        }
        // 1. interface
        try {
            if (!pluginClass.isInterface()) {
                CtClass[] ctClasses = pluginClass.getInterfaces();
                if (ctClasses != null && ctClasses.length > 0) {
                    for (CtClass ctClass : ctClasses) {
                        try {
                            transferTo(ctClass, pluginPath, classLoaderTo, protectionDomain, loadedClasses);
                        } catch (Throwable e) {
                            LOGGER.trace("Skipping class loading {} in classloader {} - " +
                                    "class has probably unresolvable dependency.", ctClass.getName(), classLoaderTo);
                        }
                    }
                }
            }
        } catch (NotFoundException e) {
        }
        // 2. superClass
        try {
            CtClass ctClass = pluginClass.getSuperclass();
            if (ctClass != null) {
                try {
                    transferTo(ctClass, pluginPath, classLoaderTo, protectionDomain, loadedClasses);
                } catch (Throwable e) {
                    LOGGER.trace("Skipping class loading {} in classloader {} - " +
                            "class has probably unresolvable dependency.", ctClass.getName(), classLoaderTo);
                }
            }
        } catch (NotFoundException e) {
        }
        pluginClass.toClass(classLoaderTo, protectionDomain);
        loadedClasses.add(pluginClass.getName());
    }

    private List<byte[]> getPluginCache(final ClassLoader classLoaderFrom, final String pluginPath) {
        List<byte[]> ret = null;
        synchronized(pluginClassCache) {
            ret = pluginClassCache.get(pluginPath);
            if (ret == null) {
                final List<byte[]> retList = new ArrayList<>();
                Scanner scanner = new ClassPathScanner();
                try {
                    scanner.scan(classLoaderFrom, pluginPath, new ScannerVisitor() {
                        @Override
                        public void visit(InputStream file) throws IOException {

                            // plugin classes are not skipped, copying the classes into the agent classloader needs them
                            ByteArrayOutputStream buffer = new ByteArrayOutputStream();

                            int readBytes;
                            byte[] data = new byte[16384];

                            while ((readBytes = file.read(data, 0, data.length)) != -1) {
                                buffer.write(data, 0, readBytes);
                            }

                            buffer.flush();
                            retList.add(buffer.toByteArray());
                        }

                    });
                } catch (IOException e) {
                    LOGGER.error("Exception while scanning 'org/hotswap/agent/plugin'", e);
                }
                ret = retList;
                pluginClassCache.put(pluginPath, ret);
            }
        }
        return ret;
    }

    /**
     * Check if the classloader can be patched.
     * Typically skip synthetic classloaders.
     *
     * @param classLoader classloader to check
     * @return if true, call patch()
     */
    public boolean isPatchAvailable(ClassLoader classLoader) {
        // we can define class in any class loader
        // exclude synthetic classloader where it does not make any sense

        // sun.reflect.DelegatingClassLoader - created automatically by JVM to optimize reflection calls
        // ByteArrayClassLoader - created by ByteBuddy for dynamic dispatchers (e.g. Mockito inline mocks)
        return classLoader != null &&
                !classLoader.getClass().getName().equals("sun.reflect.DelegatingClassLoader") &&
                !classLoader.getClass().getName().equals("jdk.internal.reflect.DelegatingClassLoader") &&
                !classLoader.getClass().getName().equals("net.bytebuddy.dynamic.loading.ByteArrayClassLoader") &&
                !classLoader.getClass().getName().equals("net.bytebuddy.utility.dispatcher.JavaDispatcher$DynamicClassLoader")
                ;
    }

    /**
     * Check if the classloader should get the classes of a plugin when the plugin needs them, not those of all plugins
     * at once. It is so for JBoss Modules: WildFly has a class loader for each of its hundreds of modules and for each
     * part of a deployment, most of them never need a plugin. The copies in all of them took about 450 MB of metaspace.
     *
     * @param classLoader classloader to check
     * @return true if the classes should be copied for each plugin separately
     */
    public boolean isPatchedOnDemand(ClassLoader classLoader) {
        for (Class<?> c = classLoader == null ? null : classLoader.getClass(); c != null; c = c.getSuperclass()) {
            if (c.getName().equals("org.jboss.modules.ModuleClassLoader")) {
                return true;
            }
        }
        return false;
    }
}
