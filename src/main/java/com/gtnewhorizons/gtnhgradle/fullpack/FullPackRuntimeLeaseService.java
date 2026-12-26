package com.gtnewhorizons.gtnhgradle.fullpack;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;

import com.gtnewhorizons.gtnhgradle.runs.MinecraftInstance;
import com.gtnewhorizons.retrofuturagradle.shadow.com.google.common.io.Closer;

/** Holds exclusive runtime leases until the Gradle build and its Minecraft process finish. */
public abstract class FullPackRuntimeLeaseService implements BuildService<BuildServiceParameters.None>, AutoCloseable {

    private final Map<Path, Path> runtimes = new HashMap<>();
    private final Closer instances = Closer.create();

    public synchronized MinecraftInstance prepare(String task, Path root, Path sourceGame, List<Path> classpath,
        Path sharedCache, boolean client) {
        try {
            return instances
                .register(MinecraftInstance.prepare(root, task, sourceGame, classpath, sharedCache, client));
        } catch (IOException failure) {
            throw new UncheckedIOException("Failed to prepare Minecraft inputs", failure);
        }
    }

    synchronized void register(Path output, FullPackInstaller.PreparedRuntime runtime) {
        instances.register(runtime);
        runtimes.put(output, runtime.directory());
    }

    /** Each build launches its own leased directory even when another build writes the same path file. */
    public synchronized Path runtime(Path output) {
        Path directory = runtimes.get(output);
        if (directory == null) throw new IllegalStateException("Full-pack runtime was not prepared for " + output);
        return directory;
    }

    public static Path leasePath(Path runtime) {
        return runtime.resolveSibling(".active-" + runtime.getFileName() + ".lock");
    }

    @Override
    public synchronized void close() {
        try {
            instances.close();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to release full-pack runtime lease", e);
        }
    }
}
