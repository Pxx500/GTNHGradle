package com.gtnewhorizons.gtnhgradle;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.tools.ToolProvider;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import com.gtnewhorizons.retrofuturagradle.shadow.com.google.common.collect.ImmutableMap;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

class FullPackModuleFunctionalTest {

    @TempDir
    Path projectDirectory;

    @Test
    void fullPackLaunchersUseTheRequestedJetBrainsRuntime() throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            listOf("runFullPack", "runFullPackServer", "prepareFullPackClientLaunch").forEach { name ->
                val metadata = tasks.named<JavaExec>(name).get().javaLauncher.get().metadata
                check(metadata.languageVersion.asInt() == 25 && metadata.vendor.contains("JetBrains")) {
                    "$name selected ${metadata.vendor} ${metadata.languageVersion}"
                }
            }
            """, StandardOpenOption.APPEND);
        createRunner("help", "-PfullPackJbr=25").build();
    }

    @Test
    void rejectsUnsupportedFullPackRuntime() throws IOException {
        setupProject();
        var result = createRunner("runFullPackServer", "-PfullPackJbr=8", "--dry-run").buildAndFail();
        assertTrue(
            result.getOutput()
                .contains("fullPackJbr must be 17, 21 or 25"));
    }

    @Test
    void requiresAnExplicitLaunchFileOutsideTheGameDirectory() throws Exception {
        setupManifestProject(0);
        Path game = projectDirectory.resolve("template");
        for (String file : List.of(
            "",
            "relative/plan.json",
            game.resolve("launch/plan.json")
                .toString())) {
            var args = new ArrayList<>(List.of("prepareFullPackClientLaunch", "-PrunDir=" + game));
            if (!file.isEmpty()) args.add("-PhorizonQaClientLaunchFile=" + file);
            var result = createRunner(args.toArray(String[]::new)).buildAndFail();
            assertTrue(
                result.getOutput()
                    .contains("-PhorizonQaClientLaunchFile="));
            assertFalse(Files.exists(game));
        }
    }

    @Test
    void preparesOneLaunchForTwoIndependentClients() throws Exception {
        setupManifestProject(0);
        Path patch = projectDirectory.resolve("bootstrap.jar");
        writeBootstrapJar(patch);
        Files.writeString(projectDirectory.resolve("qa.jar"), "production QA");
        Files.writeString(projectDirectory.resolve("local-manifest.json"), """
            {"version":1,"files":[{"path":".gtnh/launcher/lwjgl3ify-forgePatches.jar","url":"%1$s"},
                                  {"path":"falsepattern/early.jar","url":"%1$s"},
                                  {"path":"falsepattern/nested/ignored.jar","url":"%1$s"}],
             "textFiles":{"config/test.cfg":"initial"}}
            """.formatted(patch.toUri()));
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack.manifestUrl.set(file("local-manifest.json").toURI().toString())
            tasks.named("prepareFullPackClientLaunch") {
                (extensions.getByName("runtimeMods") as ConfigurableFileCollection).from(file("qa.jar"))
            }
            """, StandardOpenOption.APPEND);

        Path template = projectDirectory.resolve("shared template");
        Path descriptor = projectDirectory.resolve("shared launch/plan.json");
        createRunner(
            "prepareFullPackClientLaunch",
            "-PrunDir=" + template,
            "-PhorizonQaClientLaunchFile=" + descriptor,
            "--mcJvmArgs=-Dfixture.prepared=true",
            "--configuration-cache").build();
        var plan = JsonParser.parseString(Files.readString(descriptor))
            .getAsJsonObject();
        assertFalse(Files.exists(template.resolve(".gtnh/launch")));
        var classpath = plan.getAsJsonArray("classpath")
            .asList()
            .stream()
            .map(
                entry -> Path.of(entry.getAsString())
                    .getFileName()
                    .toString())
            .toList();
        assertTrue(classpath.contains("early.jar"));
        assertFalse(classpath.contains("ignored.jar"));
        assertTrue(Files.isDirectory(descriptor.resolveSibling("natives")));
        plan.getAsJsonArray("classpath")
            .forEach(
                entry -> assertTrue(
                    Path.of(entry.getAsString())
                        .startsWith(descriptor.getParent())));
        assertEquals(
            1,
            plan.getAsJsonArray("jvmArgs")
                .asList()
                .stream()
                .filter(arg -> "-Dfixture.prepared=true".equals(arg.getAsString()))
                .count());
        assertEquals("production QA", Files.readString(template.resolve("mods/qa.jar")));
        assertEquals("initial", Files.readString(template.resolve("config/test.cfg")));
        assertFalse(Files.exists(template.resolve("saves")));
        Files.delete(patch);
        Files.delete(projectDirectory.resolve("qa.jar"));

        Path alice = projectDirectory.resolve("Alice game");
        Path bob = projectDirectory.resolve("Bob game");
        Process first = launchPreparedClient(plan, template, alice, bob);
        try {
            Process second = launchPreparedClient(plan, template, bob, alice);
            try {
                for (Process process : List.of(first, second)) {
                    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                    assertEquals(
                        0,
                        process.exitValue(),
                        new String(
                            process.getInputStream()
                                .readAllBytes(),
                            StandardCharsets.UTF_8));
                }
                assertEquals(alice.toString(), Files.readString(alice.resolve("started.txt")));
                assertEquals(bob.toString(), Files.readString(bob.resolve("started.txt")));
                assertEquals(alice.toString(), Files.readString(alice.resolve("config/test.cfg")));
                assertEquals(bob.toString(), Files.readString(bob.resolve("config/test.cfg")));
                assertEquals("initial", Files.readString(template.resolve("config/test.cfg")));
                assertFalse(Files.exists(template.resolve("started.txt")));
            } finally {
                second.destroyForcibly();
            }
        } finally {
            first.destroyForcibly();
        }
    }

    private static Process launchPreparedClient(JsonObject plan, Path template, Path game, Path peer)
        throws IOException {
        Files.createDirectories(game.resolve("mods"));
        Files.copy(template.resolve("mods/qa.jar"), game.resolve("mods/qa.jar"));
        Files.createDirectories(game.resolve("config"));
        Files.copy(template.resolve("config/test.cfg"), game.resolve("config/test.cfg"));
        var command = new ArrayList<String>();
        command.add(
            plan.get("javaExecutable")
                .getAsString());
        plan.getAsJsonArray("jvmArgs")
            .forEach(arg -> command.add(arg.getAsString()));
        command.add("-Dfixture.peer=" + peer.resolve("started.txt"));
        command.add("-cp");
        var classpath = new ArrayList<String>();
        plan.getAsJsonArray("classpath")
            .forEach(path -> classpath.add(path.getAsString()));
        command.add(String.join(File.pathSeparator, classpath));
        command.add(
            plan.get("mainClass")
                .getAsString());
        var args = new ArrayList<String>();
        plan.getAsJsonArray("args")
            .forEach(arg -> args.add(arg.getAsString()));
        args.set(args.indexOf("--gameDir") + 1, game.toString());
        command.addAll(args);
        return new ProcessBuilder(command).directory(game.toFile())
            .redirectErrorStream(true)
            .start();
    }

    @Test
    void callerDirectoryAndRuntimeModsAreUsedDuringPackPreparation() throws Exception {
        setupManifestProject(0);
        Files.writeString(projectDirectory.resolve("local-manifest.json"), "{\"version\":1,\"files\":[]}");
        Files.writeString(projectDirectory.resolve("qa.jar"), "production QA");
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack.manifestUrl.set(file("local-manifest.json").toURI().toString())
            fullPack.serverManifestUrl.set(file("local-manifest.json").toURI().toString())
            listOf("runFullPack", "runFullPackServer").forEach { name ->
                (tasks.named(name).get().extensions.getByName("runtimeMods") as ConfigurableFileCollection)
                    .from(file("qa.jar"))
            }
            """, StandardOpenOption.APPEND);
        for (String side : List.of("Client", "Server")) {
            Path game = projectDirectory.resolve("test " + side + "/game");
            createRunner("prepareFullPack" + side, "-PrunDir=" + game, "--configuration-cache").build();
            assertEquals(
                game,
                Path.of(
                    Files.readString(
                        projectDirectory.resolve("build/fullpack/" + side.toLowerCase() + "-runtime.path"))));
            assertEquals("production QA", Files.readString(game.resolve("mods/qa.jar")));
            assertFalse(Files.exists(game.resolve("saves")));
            Path coreConfig = game.resolve("config/DreamCoreMod.properties");
            if ("Client".equals(side)) {
                assertTrue(
                    Files.readString(coreConfig)
                        .contains("showConfirmExitWindow=false"));
            } else {
                assertFalse(Files.exists(coreConfig));
            }
        }
    }

    @Test
    void localManifestAndArchivePrepareTheClientWithPersistentSaves() throws Exception {
        setupManifestProject(0);
        Path archive = projectDirectory.resolve("GTNH 2.9.0.zip");
        try (JarOutputStream zip = new JarOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new JarEntry("config/release.cfg"));
            zip.write("release config".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Files.writeString(projectDirectory.resolve("local-manifest.json"), """
            {"version":1,"files":[],"archives":[{"url":"%s"}]}
            """.formatted(archive.toUri()));
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack.manifestUrl.set(file("local-manifest.json").toURI().toString())
            """, StandardOpenOption.APPEND);
        String[] arguments = { "prepareFullPackClient", "--configuration-cache", "-Pgtnh.modules.updater=false" };
        createRunner(arguments).build();
        Path runtimePath = projectDirectory.resolve("build/fullpack/client-runtime.path");
        Path runtime = Path.of(Files.readString(runtimePath));
        assertEquals("release config", Files.readString(runtime.resolve("config/release.cfg")));
        assertTrue(Files.isSameFile(runtime.resolve("saves"), projectDirectory.resolve("run/fullpack/saves")));
        BuildResult reused = createRunner(arguments).build();
        assertTrue(
            reused.getOutput()
                .contains("Reusing configuration cache"));
        assertEquals(runtime, Path.of(Files.readString(runtimePath)));
    }

    @Test
    void stalledManifestBodyStartsANewDownloadAfterOneSecond() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/manifest.json", exchange -> {
            int attempt = requests.incrementAndGet();
            byte[] response = "{\"version\":1,\"files\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response, 0, 1);
                body.flush();
                if (attempt == 1) Thread.sleep(2500);
                body.write(response, 1, response.length - 1);
            } catch (InterruptedException interrupted) {
                Thread.currentThread()
                    .interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            setupManifestProject(
                server.getAddress()
                    .getPort());
            createRunner("prepareFullPackClient", "--configuration-cache", "-Pgtnh.modules.updater=false").build();
            assertEquals(2, requests.get(), "A stalled first body must be cancelled and downloaded again");
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void stalledManifestStopsAfterFiveIncreasingDeadlines() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        var starts = new CopyOnWriteArrayList<Long>();
        server.createContext("/manifest.json", exchange -> {
            starts.add(System.nanoTime());
            exchange.sendResponseHeaders(200, 100);
            try (var body = exchange.getResponseBody()) {
                body.write('{');
                body.flush();
                Thread.sleep(30_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread()
                    .interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            setupManifestProject(
                server.getAddress()
                    .getPort());
            BuildResult result = createRunner(
                "prepareFullPackClient",
                "--configuration-cache",
                "-Pgtnh.modules.updater=false").buildAndFail();
            assertEquals(5, starts.size());
            for (int attempt = 1; attempt <= 5; attempt++) {
                assertTrue(
                    result.getOutput()
                        .contains("attempt " + attempt + "/5 failed (" + attempt + " s limit)"));
                if (attempt < 5) {
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(starts.get(attempt) - starts.get(attempt - 1));
                    assertTrue(elapsed >= attempt * 1000L - 250, "Attempt ended before its deadline: " + attempt);
                }
            }
            assertTrue(
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - starts.getFirst()) < 25,
                "The five deadlines should total about fifteen seconds");
            assertFalse(Files.exists(projectDirectory.resolve("build/fullpack/client-runtime.path")));
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void conventionPluginRegistersFullPackTasksWithoutProjectConfiguration() throws IOException {
        setupProject();

        BuildResult result = createRunner("tasks", "--all").build();

        assertTrue(
            result.getOutput()
                .contains("prepareFullPackClient"));
        assertTrue(
            result.getOutput()
                .contains("runFullPack"));
        assertTrue(
            result.getOutput()
                .contains("prepareFullPackServer"));
        assertTrue(
            result.getOutput()
                .contains("runFullPackServer"));
    }

    @Test
    void clientSavesDefaultToTheCheckoutWithoutChangingServerPreparation() throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            tasks.register("verifyFullPackSaves") {
                doLast {
                    val client = tasks.named<
                        com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask
                    >("prepareFullPackClient").get()
                    val server = tasks.named<
                        com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask
                    >("prepareFullPackServer").get()
                    check(client.savesDirectory.get().asFile == file("run/fullpack/saves"))
                    check(!server.savesDirectory.isPresent)
                }
            }
            """, StandardOpenOption.APPEND);
        assertTrue(
            createRunner("verifyFullPackSaves").build()
                .getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void disablingModernJavaKeepsOrdinaryTasksAvailable() throws IOException {
        setupProject();

        BuildResult result = createRunner("tasks", "--all", "-Pgtnh.modules.modernJava=false").build();

        assertTrue(
            result.getOutput()
                .contains("runClient"));
        assertFalse(
            result.getOutput()
                .contains("runFullPack"));
    }

    @Test
    void runFullPackBuildsAndPreparesTheLocalProductionJar() throws IOException {
        setupProject();

        BuildResult result = createRunner("runFullPack", "--dry-run", "--configuration-cache").build();

        assertTrue(
            result.getOutput()
                .contains(":reobfJar SKIPPED"));
        assertTrue(
            result.getOutput()
                .contains(":prepareFullPackClient SKIPPED"));
        assertTrue(
            result.getOutput()
                .contains(":runFullPack SKIPPED"));
    }

    @Test
    void fullPackUsesTheMainCheckoutNameForAWorktree() throws IOException {
        setupProject();
        Files.writeString(
            projectDirectory.resolve("settings.gradle.kts"),
            "\nrootProject.name = \"CropsNH-redstone-power\"\n",
            StandardOpenOption.APPEND);
        Path gitDirectory = projectDirectory.resolveSibling("CropsNH/.git");
        Path worktreeGitDirectory = gitDirectory.resolve("worktrees/CropsNH-redstone-power");
        Files.createDirectories(worktreeGitDirectory);
        Files.writeString(projectDirectory.resolve(".git"), "gitdir: " + worktreeGitDirectory);
        Files.writeString(worktreeGitDirectory.resolve("commondir"), "../..");
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            tasks.register("verifyFullPackOwner") {
                doLast {
                    val prepare = tasks.named<
                        com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask
                    >("prepareFullPackClient").get()
                    check(prepare.owner.get() == "CropsNH")
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = createRunner("verifyFullPackOwner").build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void runFullPackServerBuildsAndPreparesTheLocalProductionJar() throws IOException {
        setupProject();

        BuildResult result = createRunner("runFullPackServer", "--dry-run", "--configuration-cache").build();

        assertTrue(
            result.getOutput()
                .contains(":reobfJar SKIPPED"));
        assertTrue(
            result.getOutput()
                .contains(":prepareFullPackServer SKIPPED"));
        assertTrue(
            result.getOutput()
                .contains(":runFullPackServer SKIPPED"));
    }

    @Test
    void cleanServerRuntimeCanBeEnabledForAutomatedRuns() throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack {
                cleanServerRuntime.set(true)
            }

            tasks.register("verifyCleanFullPackServerRuntime") {
                doLast {
                    val prepare = tasks.named<
                        com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask
                    >("prepareFullPackServer").get()
                    check(prepare.cleanRuntime.get())
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = createRunner("verifyCleanFullPackServerRuntime").build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void fullPackServerPreservesRuntimeByDefault() throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            tasks.register("verifyFullPackServerPreservesRuntime") {
                doLast {
                    val prepare = tasks.named<
                        com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask
                    >("prepareFullPackServer").get()
                    check(!prepare.cleanRuntime.get())
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = createRunner("verifyFullPackServerPreservesRuntime").build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void runFullPackUsesProductionLauncherWithoutDevelopmentMixinValidation() throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("gradle.properties"), """
            usesMixins = true
            usesMixinDebug = true
            mixinsPackage = mixin.mixins
            """, StandardOpenOption.APPEND);
        Files.createDirectories(projectDirectory.resolve("src/main/java/com/myname/mymodid/mixin/mixins"));
        Path runtime = projectDirectory.resolve("fake-runtime");
        Path launcherPatch = runtime.resolve(".gtnh/launcher/lwjgl3ify-forgePatches.jar");
        Files.createDirectories(launcherPatch.getParent());
        Files.writeString(launcherPatch, "launcher");

        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            tasks.register("verifyRunFullPackLauncher") {
                doLast {
                    val run = tasks.named<com.gtnewhorizons.retrofuturagradle.minecraft.RunMinecraftTask>(
                        "runFullPack"
                    ).get()
                    check(run.lwjglVersion.get() == 3) { "runFullPack must use LWJGL 3" }
                    check(run.javaLauncher.get().metadata.languageVersion.asInt() == 17) {
                        "runFullPack must use Java 17"
                    }
                    check(
                        run.mainClass.get() ==
                            "com.gtnewhorizons.retrofuturabootstrap.MainStartOnFirstThread"
                    ) { "runFullPack must enter through RetroFuturaBootstrap" }
                    check(
                        run.extraJvmArgs.get().contains(
                            "-Djava.system.class.loader=" +
                                "com.gtnewhorizons.retrofuturabootstrap.RfbSystemClassLoader"
                        )
                    ) { "runFullPack must install the RFB system class loader" }
                    check(
                        !run.calculateJvmArgs().contains("-Dmixin.debug.countInjections=true")
                    ) { "runFullPack must not enable development-only Mixin injection validation" }
                    run.actions.first().execute(run)
                    check(
                        run.classpath.files.first().canonicalFile ==
                            file("fake-runtime/.gtnh/launcher/lwjgl3ify-forgePatches.jar").canonicalFile
                    ) { "lwjgl3ify forgePatches must be first on the launch classpath" }
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = createRunner("verifyRunFullPackLauncher", "-PrunDir=" + runtime).build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void runFullPackStartsWhenEarlyDependenciesDirectoryDoesNotExist() throws IOException {
        setupProject();
        Path runtime = projectDirectory.resolve("fake-runtime");
        Path launcherPatch = runtime.resolve(".gtnh/launcher/lwjgl3ify-forgePatches.jar");
        Files.createDirectories(launcherPatch.getParent());
        Files.writeString(launcherPatch, "launcher");

        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            tasks.register("verifyRunFullPackStartsWithoutEarlyDependencies") {
                doLast {
                    val run = tasks.named<com.gtnewhorizons.retrofuturagradle.minecraft.RunMinecraftTask>(
                        "runFullPack"
                    ).get()
                    run.actions.first().execute(run)
                    check(run.workingDir.canonicalFile == file("fake-runtime").canonicalFile)
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = createRunner("verifyRunFullPackStartsWithoutEarlyDependencies", "-PrunDir=" + runtime)
            .build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void runFullPackLaunchesThePreparedBootstrapWithConfigurationCache(boolean externalDirectory) throws IOException {
        setupManifestProject(0);
        Path runtime = projectDirectory.resolve("fake-runtime");
        Path launcherPatch = runtime.resolve(".gtnh/launcher/lwjgl3ify-forgePatches.jar");
        writeBootstrapJar(launcherPatch);
        Files.writeString(projectDirectory.resolve("local-manifest.json"), """
            {"version":1,"files":[{"path":".gtnh/launcher/lwjgl3ify-forgePatches.jar","url":"%s"}]}
            """.formatted(launcherPatch.toUri()));
        Path runtimePathFile = projectDirectory.resolve("build/fullpack/client-runtime.path");
        Files.createDirectories(runtimePathFile.getParent());
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack.manifestUrl.set(file("local-manifest.json").toURI().toString())
            tasks.named("prepareFullPackClient") {
                val pathFile = layout.buildDirectory.file("fullpack/client-runtime.path")
                doLast { pathFile.get().asFile.writeText("another-launch") }
            }
            tasks.named("runFullPack") {
                setDependsOn(if (project.hasProperty("runDir")) emptyList<Any>() else listOf("prepareFullPackClient"))
            }
            """, StandardOpenOption.APPEND);

        String[] arguments = { "runFullPack", "--configuration-cache", "-Pgtnh.modules.updater=false" };
        if (externalDirectory) {
            Files.writeString(
                runtimePathFile,
                projectDirectory.resolve("another-launch")
                    .toString());
            arguments = new String[] { "runFullPack", "--configuration-cache", "-Pgtnh.modules.updater=false",
                "-PrunDir=" + runtime };
        }
        BuildResult first = createRunner(arguments).build();
        assertTrue(
            first.getOutput()
                .contains("prepared bootstrap launched"));
        BuildResult reused = createRunner(arguments).build();
        assertTrue(
            reused.getOutput()
                .contains("Reusing configuration cache"));
        assertTrue(
            reused.getOutput()
                .contains("prepared bootstrap launched"));
    }

    private void writeBootstrapJar(Path launcherPatch) throws IOException {
        Files.createDirectories(launcherPatch.getParent());
        Path source = projectDirectory.resolve("bootstrap-source");
        Files.createDirectories(source);
        Path main = source.resolve("MainStartOnFirstThread.java");
        Path loader = source.resolve("RfbSystemClassLoader.java");
        Files.writeString(
            main,
            """
                package com.gtnewhorizons.retrofuturabootstrap;
                public class MainStartOnFirstThread {
                    public static void main(String[] args) throws Exception {
                        Class.forName("xyz.wagyourtail.jvmdg.j18.stub.java_base.J_L_System");
                        if (Boolean.getBoolean("fixture.prepared")) {
                            var game = java.nio.file.Path.of(args[java.util.Arrays.asList(args).indexOf("--gameDir") + 1]);
                            if (!game.equals(java.nio.file.Path.of("").toAbsolutePath())
                                    || !java.nio.file.Files.readString(game.resolve("mods/qa.jar")).equals("production QA")) {
                                throw new IllegalStateException("expected a private game directory with the prepared mod");
                            }
                            java.nio.file.Files.writeString(game.resolve("config/test.cfg"), game.toString());
                            java.nio.file.Files.writeString(game.resolve("started.txt"), game.toString());
                            var peer = java.nio.file.Path.of(System.getProperty("fixture.peer"));
                            for (int i = 0; i < 100 && !java.nio.file.Files.exists(peer); i++) Thread.sleep(100);
                            if (!java.nio.file.Files.exists(peer)) throw new IllegalStateException("peer did not start concurrently");
                        }
                        System.out.println("prepared bootstrap launched");
                    }
                }
                """);
        Files.writeString(loader, """
            package com.gtnewhorizons.retrofuturabootstrap;
            public class RfbSystemClassLoader extends ClassLoader {
                public RfbSystemClassLoader(ClassLoader parent) { super(parent); }
            }
            """);
        assertEquals(
            0,
            ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "--release", "17", "-d", source.toString(), main.toString(), loader.toString()));
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(launcherPatch))) {
            for (String name : new String[] { "MainStartOnFirstThread", "RfbSystemClassLoader" }) {
                String entry = "com/gtnewhorizons/retrofuturabootstrap/" + name + ".class";
                jar.putNextEntry(new JarEntry(entry));
                Files.copy(source.resolve(entry), jar);
                jar.closeEntry();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void runFullPackServerUsesProductionDedicatedServerLauncher(boolean externalDirectory) throws IOException {
        setupManifestProject(0);
        Files.writeString(projectDirectory.resolve("gradle.properties"), """
            usesMixins = true
            usesMixinDebug = true
            mixinsPackage = mixin.mixins
            """, StandardOpenOption.APPEND);
        Files.createDirectories(projectDirectory.resolve("src/main/java/com/myname/mymodid/mixin/mixins"));
        Files.writeString(projectDirectory.resolve("server-manifest.json"), "{\"version\":1,\"files\":[]}");
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack.serverManifestUrl.set(file("server-manifest.json").toURI().toString())
            tasks.named<com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask>("prepareFullPackServer") {
                localModJar.set(layout.projectDirectory.file("local-mod.jar"))
            }
            tasks.register("verifyRunFullPackServerLauncher") {
                val external = project.hasProperty("runDir")
                if (!external) dependsOn("prepareFullPackServer")
                doLast {
                    val run = tasks.named<com.gtnewhorizons.retrofuturagradle.minecraft.RunMinecraftTask>(
                        "runFullPackServer"
                    ).get()
                    check(
                        run.side ==
                            com.gtnewhorizons.retrofuturagradle.util.Distribution.DEDICATED_SERVER
                    ) { "runFullPackServer must use the dedicated server distribution" }
                    check(run.javaLauncher.get().metadata.languageVersion.asInt() == 17) {
                        "runFullPackServer must use Java 17"
                    }
                    check(
                        run.mainClass.get() == "-jar"
                    ) { "runFullPackServer must use the server launcher's executable JAR" }
                    val prepared = if (external) file("fake-server-runtime") else {
                        val path = file("build/fullpack/server-runtime.path")
                        val directory = file(path.readText())
                        path.writeText("another-launch")
                        directory
                    }
                    val launchArgs = run.argumentProviders.single().asArguments()
                    check(
                        file(launchArgs.first()).canonicalFile ==
                            prepared.resolve("lwjgl3ify-forgePatches.jar").canonicalFile
                    ) { "runFullPackServer must launch the patch from the prepared runtime" }
                    check(launchArgs.contains("nogui")) {
                        "runFullPackServer must disable the server GUI"
                    }
                    check(
                        run.extraJvmArgs.get().contains(
                            "-Djava.system.class.loader=" +
                                "com.gtnewhorizons.retrofuturabootstrap.RfbSystemClassLoader"
                        )
                    ) { "runFullPackServer must install the RFB system class loader" }
                    check(
                        !run.calculateJvmArgs().contains("-Dmixin.debug.countInjections=true")
                    ) { "runFullPackServer must not enable development-only Mixin injection validation" }
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = externalDirectory
            ? createRunner(
                "verifyRunFullPackServerLauncher",
                "-PrunDir=" + projectDirectory.resolve("fake-server-runtime")).build()
            : createRunner("verifyRunFullPackServerLauncher").build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void customMavenLocalRepositoryOverridesDailyWithConfigurationCache() throws IOException {
        setupProject();
        Path repository = projectDirectory.resolve("custom-maven-local");
        Path versionDirectory = repository.resolve("example/OtherMod/1.0");
        Files.createDirectories(versionDirectory);
        Files.writeString(versionDirectory.resolve("OtherMod-1.0.jar"), "local dependency");
        Files.writeString(versionDirectory.resolve("OtherMod-1.0.module"), """
            {"variants": [{
                "name": "reobfElements",
                "attributes": {"com.gtnewhorizons.retrofuturagradle.obfuscation": "srg"},
                "files": [{"name": "OtherMod-1.0.jar"}]
            }]}
            """);
        Files.writeString(projectDirectory.resolve("local-mod.jar"), "local mod");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress()
            .getPort();
        String manifest = """
            {"version": 1, "files": [{
                "owner": "OtherMod", "path": "mods/other.jar",
                "maven": "example:OtherMod:2.0", "url": "http://127.0.0.1:%d/daily.jar"
            }]}
            """.formatted(port);
        server.createContext("/", exchange -> {
            byte[] response = (exchange.getRequestURI()
                .getPath()
                .equals("/manifest.json") ? manifest : "daily dependency").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response);
            }
        });
        server.start();
        try {
            Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

                fullPack {
                    manifestUrl.set("http://127.0.0.1:%d/manifest.json")
                    preferMavenLocal.set(true)
                    cacheDirectory.set(layout.projectDirectory.dir("fullpack-cache"))
                }
                tasks.named<com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask>(
                    "prepareFullPackClient"
                ) {
                    localModJar.set(layout.projectDirectory.file("local-mod.jar"))
                    productionOverlayFiles.setFrom(emptyList<Any>())
                    productionOverlayArtifacts.set(emptyMap())
                    requestedProductionModules.set(listOf("example:OtherMod:1.0"))
                }
                check(repositories.none { it.name == "MavenLocal" })
                """.formatted(port), StandardOpenOption.APPEND);
            String[] arguments = { "prepareFullPackClient", "--configuration-cache", "-Pgtnh.modules.updater=false",
                "-Dmaven.repo.local=" + repository };
            createRunner(arguments).build();
            Path runtime = Path.of(Files.readString(projectDirectory.resolve("build/fullpack/client-runtime.path")));
            assertEquals("local dependency", Files.readString(runtime.resolve("mods/other.jar")));

            BuildResult reused = createRunner(arguments).build();
            assertTrue(
                reused.getOutput()
                    .contains("Reusing configuration cache"));
            assertEquals("local dependency", Files.readString(runtime.resolve("mods/other.jar")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void devDependencyIsMirroredAsAnSrgProductionArtifactWithoutAClassifier() throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            dependencies {
                api("com.github.GTNewHorizons:ModularUI2:2.3.85-1.7.10:dev")
            }

            tasks.register("verifyFullPackProductionDependencies") {
                doLast {
                    val production = configurations.getByName("fullPackProductionMods")
                    val dependency = production.dependencies.single {
                        it.group == "com.github.GTNewHorizons" && it.name == "ModularUI2"
                    } as ExternalModuleDependency
                    check(dependency.artifacts.isEmpty())
                    check(
                        production.attributes.getAttribute(
                            com.gtnewhorizons.retrofuturagradle.ObfuscationAttribute.OBFUSCATION_ATTRIBUTE
                        )?.name == "srg"
                    )
                }
            }
            """, StandardOpenOption.APPEND);

        BuildResult result = createRunner("verifyFullPackProductionDependencies").build();

        assertTrue(
            result.getOutput()
                .contains("BUILD SUCCESSFUL"));
    }

    @Test
    void oldRuntimeCleanupRequiresExplicitApplyAndPreservesWorlds() throws Exception {
        setupManifestProject(0);
        Path root = projectDirectory.resolve("fullpack-cache/runs");
        Path project = root.resolve("OldMod")
            .resolve("a".repeat(64))
            .resolve("client");
        Path old = project.resolve("b".repeat(64));
        Path world = project.resolve("c".repeat(64));
        Path unknown = project.resolve("other");
        Path recentlyUsed = project.resolve("f".repeat(64));
        Path server = root.resolve("server/000");
        Path recent = root.resolve("server/001");
        for (Path runtime : List.of(old, world, unknown, server, recent, recentlyUsed))
            Files.createDirectories(runtime.resolve("mods"));
        Files.writeString(root.resolve("server/.identity-000"), "d".repeat(64));
        Files.writeString(root.resolve("server/.identity-001"), "e".repeat(64));
        Path save = Files.writeString(
            Files.createDirectories(world.resolve("saves/MyWorld"))
                .resolve("level.dat"),
            "save");
        Path marker = Files.writeString(project.resolve(".last-used-" + old.getFileName()), "");
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList())
                Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.fromMillis(1000));
        }
        Files.writeString(project.resolve(".last-used-" + recentlyUsed.getFileName()), "");
        Files.writeString(recent.resolve("active.txt"), "recent");
        BuildResult preview = createRunner("cleanOldFullPackRuns", "--configuration-cache").build();
        assertTrue(
            preview.getOutput()
                .contains("would remove " + old));
        assertTrue(Files.isDirectory(old));
        assertFalse(Files.exists(project.resolve(".active-" + old.getFileName() + ".lock")));
        createRunner("cleanOldFullPackRuns", "--apply", "--configuration-cache").build();
        assertFalse(Files.exists(old));
        assertFalse(Files.exists(marker));
        assertTrue(Files.isDirectory(recentlyUsed));
        assertFalse(Files.exists(server));
        assertTrue(Files.isDirectory(recent));
        assertTrue(Files.isDirectory(unknown));
        assertEquals("save", Files.readString(save));
    }

    private void setupManifestProject(int port) throws IOException {
        setupProject();
        Files.writeString(projectDirectory.resolve("local-mod.jar"), "local mod");
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """

            fullPack {
                manifestUrl.set("http://127.0.0.1:%d/manifest.json")
                cacheDirectory.set(layout.projectDirectory.dir("fullpack-cache"))
            }
            tasks.named<com.gtnewhorizons.gtnhgradle.fullpack.PrepareFullPackClientTask>(
                "prepareFullPackClient"
            ) {
                localModJar.set(layout.projectDirectory.file("local-mod.jar"))
                productionOverlayFiles.setFrom(emptyList<Any>())
                productionOverlayArtifacts.set(emptyMap())
                requestedProductionModules.set(emptyList())
            }
            """.formatted(port), StandardOpenOption.APPEND);
    }

    private void setupProject() throws IOException {
        Files.writeString(projectDirectory.resolve("settings.gradle.kts"), """
            pluginManagement {
                repositories {
                    maven {
                        name = "GTNH Maven"
                        url = uri("https://nexus.gtnewhorizons.com/repository/public/")
                    }
                    gradlePluginPortal()
                    mavenCentral()
                    mavenLocal()
                }
            }
            plugins {
                id("com.gtnewhorizons.gtnhsettingsconvention")
            }
            """);
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """
            plugins {
                id("com.gtnewhorizons.gtnhconvention")
            }
            """);
        Files.writeString(projectDirectory.resolve("gradle.properties"), """
            modName = MyMod
            modId = mymodid
            modGroup = com.myname.mymodid
            enableModernJavaSyntax = true
            enableGenericInjection = true
            """);
        String javaHomes = System.getenv("ORG_GRADLE_PROJECT_org.gradle.java.installations.paths");
        if (javaHomes != null) {
            Files.writeString(
                projectDirectory.resolve("gradle.properties"),
                "org.gradle.java.installations.paths=" + javaHomes + "\n",
                java.nio.file.StandardOpenOption.APPEND);
        }
        Files.createDirectories(projectDirectory.resolve("src/main/java/com/myname/mymodid"));
    }

    private GradleRunner createRunner(String... arguments) {
        return GradleRunner.create()
            .withEnvironment(ImmutableMap.of("VERSION", "1.0.0"))
            .withArguments(arguments)
            .forwardOutput()
            .withPluginClasspath()
            .withProjectDir(projectDirectory.toFile());
    }

}
