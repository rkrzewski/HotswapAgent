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

import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.util.HashSet;
import java.util.Set;

import org.hotswap.agent.command.Command;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.logging.AgentLogger;

/**
 * Runs the garbage collector after an application was undeployed, until the JVM unloads its classes.
 * <p>
 * A debugger redefines all classes of a name, also those of the undeployed application. JetBrains Runtime 21 and 25 mixes
 * them up with the classes of the application deployed again, see {@link RedefinedCopies}. That can link a subclass, e.g.
 * a proxy, to the superclass of the other application, which no other redefinition can repair. Without the garbage
 * collection the classes stay loaded until the next full one, in a development server usually for hours.
 */
public class ClosedClassLoaderCollector implements Command {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(ClosedClassLoaderCollector.class);

    // one collection is rarely enough: finalizers have to run, and the undeployment releases some references later
    private static final int[] DELAYS = { 1000, 1000, 1000, 2000, 5000, 15000, 60000 };

    // number of attempts after which the user is told, about 10 seconds
    private static final int WARNING_ATTEMPT = 5;

    // milliseconds to wait for the JVM to report class loaders found by the garbage collection
    private static final long REPORT_TIMEOUT = 200;

    private final Scheduler scheduler;
    private final Runnable garbageCollector;

    // Phantom references: a weak one is cleared too early, while an object to be finalized still refers to the class loader.
    private final ReferenceQueue<ClassLoader> unloaded = new ReferenceQueue<>();
    // guarded by this
    private final Set<Reference<? extends ClassLoader>> closed = new HashSet<>();
    private int attempt;

    public ClosedClassLoaderCollector(Scheduler scheduler) {
        this(scheduler, System::gc);
    }

    ClosedClassLoaderCollector(Scheduler scheduler, Runnable garbageCollector) {
        this.scheduler = scheduler;
        this.garbageCollector = garbageCollector;
    }

    public synchronized void closed(ClassLoader classLoader) {
        closed.add(new PhantomReference<>(classLoader, unloaded));
        attempt = 0;
        // already scheduled, it starts to wait again
        scheduler.scheduleCommand(this, DELAYS[0]);
    }

    @Override
    public void executeCommand() {
        garbageCollector.run();
        synchronized (this) {
            removeUnloaded();
            if (closed.isEmpty()) {
                if (attempt >= WARNING_ATTEMPT) {
                    LOGGER.info("The undeployed application was unloaded, hot swap by a debugger works again.");
                }
                LOGGER.debug("Classes of closed class loaders were unloaded.");
                return;
            }
            if (++attempt == WARNING_ATTEMPT) {
                LOGGER.warning("The undeployed application is still in memory, something refers to {} of its class loaders. "
                        + "Hot swap by a debugger can fail (JDWP error 113, IllegalAccessError) until the server is restarted.",
                        closed.size());
            }
            if (attempt < DELAYS.length) {
                scheduler.scheduleCommand(this, DELAYS[attempt]);
            } else {
                LOGGER.debug("Closed class loaders are still in use: {}", closed.size());
                closed.clear();
            }
        }
    }

    private void removeUnloaded() {
        try {
            Reference<? extends ClassLoader> reference;
            while (!closed.isEmpty() && (reference = unloaded.remove(REPORT_TIMEOUT)) != null) {
                closed.remove(reference);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String toString() {
        return "ClosedClassLoaderCollector";
    }
}
