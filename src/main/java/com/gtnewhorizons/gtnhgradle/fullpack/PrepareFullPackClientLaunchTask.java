package com.gtnewhorizons.gtnhgradle.fullpack;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.inject.Inject;

import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.invocation.Gradle;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import com.google.gson.Gson;
import com.gtnewhorizons.retrofuturagradle.minecraft.RunMinecraftTask;
import com.gtnewhorizons.retrofuturagradle.util.Distribution;

/** Prepares the client inputs and Java invocation for a caller to launch. */
@DisableCachingByDefault(because = "The caller owns and copies the prepared runtime")
public abstract class PrepareFullPackClientLaunchTask extends RunMinecraftTask {

    @Inject
    public PrepareFullPackClientLaunchTask(Gradle gradle) {
        super(Distribution.CLIENT, gradle);
    }

    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    @Internal
    public abstract DirectoryProperty getSourceNatives();

    @Internal
    public abstract RegularFileProperty getLaunchFile();

    @Override
    @TaskAction
    public void exec() {
        if (!"0".equals(getAccessToken().get())) {
            throw new GradleException("A prepared FullPack client launch requires an offline Minecraft identity");
        }
        final Path descriptor = getLaunchFile().get()
            .getAsFile()
            .toPath();
        try {
            final Path launch = Files.createDirectory(descriptor.getParent());
            final List<String> classpath = new ArrayList<>();
            for (File entry : getClasspath()) {
                final Path source = entry.toPath();
                final Path target = launch.resolve("classpath")
                    .resolve(Integer.toString(classpath.size()))
                    .resolve(source.getFileName());
                if (Files.isDirectory(source)) {
                    copyDirectory(source, target);
                } else if (Files.isRegularFile(source)) {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
                classpath.add(target.toString());
            }
            final Path natives = launch.resolve("natives");
            copyDirectory(
                getSourceNatives().get()
                    .getAsFile()
                    .toPath(),
                natives);
            systemProperty("java.library.path", natives + File.pathSeparator + System.getProperty("java.library.path"));

            final List<String> args = new ArrayList<>(getArgs());
            getArgumentProviders().forEach(
                provider -> provider.asArguments()
                    .forEach(args::add));
            final Map<String, Object> plan = new LinkedHashMap<>();
            plan.put(
                "javaExecutable",
                getJavaLauncher().get()
                    .getExecutablePath()
                    .getAsFile()
                    .getAbsolutePath());
            plan.put("classpath", classpath);
            plan.put("mainClass", getMainClass().get());
            plan.put("jvmArgs", getAllJvmArgs());
            plan.put("args", args);
            Files.writeString(descriptor, new Gson().toJson(plan), StandardOpenOption.CREATE_NEW);
            getLogger().lifecycle("Prepared FullPack client launch at {}", descriptor);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare the FullPack client launch", e);
        }
    }

    private void copyDirectory(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        getFileSystemOperations().copy(copy -> {
            copy.from(source);
            copy.into(target);
        });
    }
}
