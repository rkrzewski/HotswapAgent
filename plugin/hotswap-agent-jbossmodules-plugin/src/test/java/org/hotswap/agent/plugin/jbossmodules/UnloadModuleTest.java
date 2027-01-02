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
package org.hotswap.agent.plugin.jbossmodules;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.hotswap.agent.config.PluginManager;
import org.jboss.modules.Module;
import org.jboss.modules.ModuleFinder;
import org.jboss.modules.ModuleLoader;
import org.jboss.modules.ModuleSpec;
import org.junit.Before;
import org.junit.Test;

/**
 * Only the class loader of a module which was really unloaded is discarded.
 */
public class UnloadModuleTest {

    private static final String MODULE = "test.module";
    private static final String ALIAS = "test.alias";

    private final TestModuleLoader moduleLoader = new TestModuleLoader();
    private Module module;

    @Before
    public void before() throws Exception {
        module = moduleLoader.loadModule(MODULE);
        assertSame(module, moduleLoader.loadModule(ALIAS));
        assertFalse(isDiscarded());
    }

    @Test
    public void unloadedModuleIsDiscarded() {
        assertTrue(moduleLoader.unload(MODULE, module));

        assertTrue(isDiscarded());
    }

    @Test
    public void moduleIsUsableAfterUnloadingUnknownName() throws Exception {
        assertFalse(moduleLoader.unload("test.unknown", module));

        assertSame(module, moduleLoader.loadModule(MODULE));
        assertFalse(isDiscarded());
    }

    @Test
    public void moduleIsUsableAfterUnloadingAlias() throws Exception {
        assertTrue(moduleLoader.unload(ALIAS, module));

        assertSame(module, moduleLoader.loadModule(MODULE));
        assertFalse(isDiscarded());
    }

    private boolean isDiscarded() {
        return PluginManager.getInstance().isDiscarded(module.getClassLoader());
    }

    private static class TestModuleLoader extends ModuleLoader {

        TestModuleLoader() {
            super(new ModuleFinder[]{new ModuleFinder() {
                @Override
                public ModuleSpec findModule(String name, ModuleLoader delegateLoader) {
                    if (name.equals(MODULE)) {
                        return ModuleSpec.build(MODULE).create();
                    }
                    return name.equals(ALIAS) ? ModuleSpec.buildAlias(ALIAS, MODULE).create() : null;
                }
            }});
        }

        boolean unload(String name, Module module) {
            return unloadModuleLocal(name, module);
        }
    }
}
