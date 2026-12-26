package com.gtnewhorizons.gtnhgradle.fullpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;

import de.undercouch.gradle.tasks.download.DownloadAction;

class FullPackInstallerTest {

    private final Project project = ProjectBuilder.builder()
        .build();

    @TempDir
    Path temporaryDirectory;

    @Test
    void callerOwnedClientDisablesExitConfirmationWithoutChangingPackConfig() throws Exception {
        String configPath = "config/DreamCoreMod.properties";
        String original = "showConfirmExitWindow=true\npatchItemFocusWarding=false\n";
        FullPackManifest.File config = file(null, "/DreamCoreMod.properties", configPath, null);
        FullPackManifest manifest = manifest("exit-dialog", List.of(config), List.of(), Map.of());
        Path cacheRoot = temporaryDirectory.resolve("cache");
        Path cachedConfig = cache(cacheRoot, config, bytes(original));
        Path local = Files.writeString(temporaryDirectory.resolve("mod.jar"), "local mod");
        FullPackInstaller installer = installer(cacheRoot);

        Path isolated = installer.prepare(
            manifest,
            "CurrentMod",
            local,
            List.of(),
            "client",
            false,
            null,
            null,
            temporaryDirectory.resolve("test"));
        Properties properties = new Properties();
        try (var input = Files.newInputStream(isolated.resolve(configPath))) {
            properties.load(input);
        }
        assertEquals("false", properties.getProperty("showConfirmExitWindow"));
        assertEquals("false", properties.getProperty("patchItemFocusWarding"));
        assertEquals(original, Files.readString(cachedConfig));

        Path ordinary = installer.prepare(manifest, "CurrentMod", local, List.of(), "client", false);
        assertEquals(original, Files.readString(ordinary.resolve(configPath)));
    }

    @Test
    void callerDirectoryContainsPackAndOverlaysWithoutSharedSaves() throws Exception {
        FullPackManifest manifest = manifest("digest", List.of(), List.of(), Map.of("config/pack.cfg", "pack"));
        Path local = Files.writeString(temporaryDirectory.resolve("mod.jar"), "local mod");
        Path extra = Files.writeString(temporaryDirectory.resolve("qa.jar"), "qa mod");
        Path cache = temporaryDirectory.resolve("cache");
        Path game = temporaryDirectory.resolve("test run/game");
        Path saves = temporaryDirectory.resolve("persistent-saves");
        Path actual = installer(cache).prepare(
            manifest,
            "CurrentMod",
            local,
            List.of(new FullPackDependencyOverlayPlanner.Overlay("mods/qa.jar", extra)),
            "client",
            false,
            null,
            saves,
            game);
        assertEquals(game, actual);
        assertEquals("local mod", Files.readString(game.resolve("mods/CurrentMod.jar")));
        assertEquals("qa mod", Files.readString(game.resolve("mods/qa.jar")));
        assertEquals("pack", Files.readString(game.resolve("config/pack.cfg")));
        assertFalse(Files.exists(saves));
        assertFalse(Files.exists(cache.resolve("runs")));
        assertThrows(
            IllegalArgumentException.class,
            () -> installer(cache)
                .prepare(manifest, "CurrentMod", local, List.of(), "client", true, null, saves, game));
        assertEquals("local mod", Files.readString(game.resolve("mods/CurrentMod.jar")));
    }

    @Test
    void changedClientInputsKeepTheSameCheckoutWorlds() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path checkout = temporaryDirectory.resolve("checkout & spaces");
        Path saves = checkout.resolve("run/fullpack/saves");
        Files.createDirectories(checkout);
        Path localJar = Files.write(checkout.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("cache & spaces"));
        Path first = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, null, saves);
        Files.createDirectories(first.resolve("saves/MyWorld"));
        Files.writeString(first.resolve("saves/MyWorld/level.dat"), "world data");
        assertEquals("world data", Files.readString(saves.resolve("MyWorld/level.dat")));

        Files.write(localJar, bytes("second"));
        Path second = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, null, saves);
        assertEquals(first, second);
        assertEquals("world data", Files.readString(second.resolve("saves/MyWorld/level.dat")));
        Files.writeString(second.resolve("saves/MyWorld/level.dat"), "updated world");
        assertEquals("updated world", Files.readString(first.resolve("saves/MyWorld/level.dat")));
    }

    @Test
    void runtimeCleanupAndCleanPreparationLeavePersistentWorldsIntact() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path saves = temporaryDirectory.resolve("checkout/run/fullpack/saves");
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("cache"));
        Path first = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, null, saves);
        Files.createDirectories(first.resolve("saves/MyWorld"));
        Files.writeString(first.resolve("saves/MyWorld/level.dat"), "world data");
        Files.setLastModifiedTime(
            FullPackCacheCleanup.lastUsed(first),
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofHours(25))));

        Files.write(localJar, bytes("second"));
        Path second = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, null, saves);
        assertEquals(first, second);
        assertEquals("world data", Files.readString(second.resolve("saves/MyWorld/level.dat")));
        assertEquals(
            second,
            installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", true, null, saves));
        assertEquals("world data", Files.readString(second.resolve("saves/MyWorld/level.dat")));

        Path otherSaves = temporaryDirectory.resolve("other-checkout/run/fullpack/saves");
        Path other = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, null, otherSaves);
        assertFalse(Files.exists(other.resolve("saves/MyWorld")));
        assertEquals("world data", Files.readString(saves.resolve("MyWorld/level.dat")));
    }

    @Test
    void cleanupKeepsOldRuntimesContainingRealWorlds() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("cache"));
        Path old = installer.prepare(manifest, "CurrentMod", localJar);
        Files.createDirectories(old.resolve("saves/MyWorld"));
        Files.writeString(old.resolve("saves/MyWorld/level.dat"), "old world");
        Files.setLastModifiedTime(
            FullPackCacheCleanup.lastUsed(old),
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofHours(25))));

        Path saves = temporaryDirectory.resolve("checkout/run/fullpack/saves");
        installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, null, saves);
        assertEquals("old world", Files.readString(old.resolve("saves/MyWorld/level.dat")));
    }

    @Test
    void localModAndDependencyOverlaysReplaceReleasedFilesBeforeTextFilesAreWritten() throws Exception {
        FullPackManifest.MavenModule module = new FullPackManifest.MavenModule("g", "dependency", "1.0");
        FullPackManifest manifest = manifest(
            "digest",
            List.of(
                file("CurrentMod", "/current.jar", "mods/current-release.jar", null),
                file("DependencyMod", "/dependency.jar", "mods/dependency-release.jar", module)),
            List.of(),
            Map.of("config/generated.cfg", "generated", "mods/current-release.jar", "temporary"));
        Path currentJar = Files.write(temporaryDirectory.resolve("current-local.jar"), bytes("local-current"));
        Path dependencyJar = Files.write(temporaryDirectory.resolve("dependency-local.jar"), bytes("local-dependency"));
        FullPackDependencyOverlayPlanner.Overlay overlay = new FullPackDependencyOverlayPlanner.Overlay(
            "mods/dependency-release.jar",
            dependencyJar);

        Path runtime = installer(temporaryDirectory.resolve("fullpack"))
            .prepare(manifest, "CurrentMod", currentJar, List.of(overlay));

        assertFalse(Files.exists(runtime.resolve("mods/current-local.jar")));
        assertArrayEquals(bytes("local-current"), Files.readAllBytes(runtime.resolve("mods/current-release.jar")));
        assertArrayEquals(
            bytes("local-dependency"),
            Files.readAllBytes(runtime.resolve("mods/dependency-release.jar")));
        assertEquals("generated", Files.readString(runtime.resolve("config/generated.cfg")));
        assertTrue(
            runtime.toString()
                .contains("client"));
    }

    @Test
    void archivesExtractInOrderWithDirectoryExclusionsAndKeepExisting() throws Exception {
        byte[] config = zip(
            Map.of(
                "config/client.cfg",
                bytes("config"),
                "config/server/secret.cfg",
                bytes("server"),
                "generated.txt",
                bytes("archive"),
                "shared.txt",
                bytes("first")));
        byte[] translations = zip(Map.of("shared.txt", bytes("second"), "lang/en_US.lang", bytes("translation")));
        FullPackManifest.Archive configArchive = archive("/config.zip", List.of("config/server"), false);
        FullPackManifest.Archive translationsArchive = archive("/translations.zip", List.of(), true);
        FullPackManifest manifest = manifest(
            "archives",
            List.of(),
            List.of(configArchive, translationsArchive),
            Map.of("generated.txt", "text"));
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        cache(cacheRoot, configArchive, config);
        cache(cacheRoot, translationsArchive, translations);
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));

        Path runtime = installer(cacheRoot).prepare(manifest, "CurrentMod", localJar);

        assertEquals("config", Files.readString(runtime.resolve("config/client.cfg")));
        assertFalse(Files.exists(runtime.resolve("config/server/secret.cfg")));
        assertEquals("first", Files.readString(runtime.resolve("shared.txt")));
        assertEquals("translation", Files.readString(runtime.resolve("lang/en_US.lang")));
        assertEquals("text", Files.readString(runtime.resolve("generated.txt")));
    }

    @Test
    void newClientRuntimeCreatesEditableDefaultOptionsFile() throws Exception {
        FullPackManifest.Archive configArchive = archive("/config.zip", List.of(), false);
        FullPackManifest manifest = manifest("audio", List.of(), List.of(configArchive), Map.of());
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        cache(
            cacheRoot,
            configArchive,
            zip(
                Map.of(
                    "options.txt",
                    bytes("fov:0.0\nlang:en_US\nsoundCategory_master:1.0\nsoundCategory_music:1.0\n"))));
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        Path overrides = temporaryDirectory.resolve("user-settings/options.txt");

        Path runtime = installer(cacheRoot)
            .prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, overrides);
        String options = Files.readString(runtime.resolve("options.txt"));

        assertTrue(
            Files.readString(overrides)
                .contains("fov:1.0"));
        assertTrue(options.contains("fov:1.0"));
        assertTrue(options.contains("guiScale:2"));
        assertTrue(options.contains("lang:en_US"));
        assertTrue(options.contains("soundCategory_master:0.5"));
        assertTrue(options.contains("soundCategory_music:0.1"));
        assertTrue(options.contains("soundCategory_weather:0.0"));
        assertFalse(options.contains("soundCategory_master:1.0"));
    }

    @Test
    void clientOptionsOverrideAppliesToNewAndReusedRuntime() throws Exception {
        FullPackManifest manifest = manifest(
            "options",
            List.of(),
            List.of(),
            Map.of("options.txt", "fov:0.0\nguiScale:3\nlang:en_US\nsoundCategory_music:1.0\n"));
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        Path overrides = Files.writeString(
            temporaryDirectory.resolve("local-options.txt"),
            "fov:1.0\nguiScale:2\nsoundCategory_music:0.25\n");
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        Path runtime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, overrides);
        String firstOptions = Files.readString(runtime.resolve("options.txt"));
        assertTrue(firstOptions.contains("fov:1.0"));
        assertTrue(firstOptions.contains("guiScale:2"));
        assertTrue(firstOptions.contains("soundCategory_music:0.25"));
        assertTrue(firstOptions.contains("lang:en_US"));

        Files.writeString(runtime.resolve("options.txt"), "fov:0.5\nguiScale:3\nlang:pl_PL\n");
        Path reused = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client", false, overrides);
        String reusedOptions = Files.readString(reused.resolve("options.txt"));
        assertEquals(runtime, reused);
        assertTrue(reusedOptions.contains("fov:1.0"));
        assertTrue(reusedOptions.contains("guiScale:2"));
        assertTrue(reusedOptions.contains("lang:pl_PL"));
    }

    @Test
    void zipEntryCannotEscapeTheRuntime() throws Exception {
        FullPackManifest.Archive archive = archive("/unsafe.zip", List.of(), false);
        FullPackManifest manifest = manifest("unsafe", List.of(), List.of(archive), Map.of());
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        cache(cacheRoot, archive, zip(Map.of("../escaped.txt", bytes("escaped"))));
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));

        IllegalArgumentException error = assertThrows(
            IllegalArgumentException.class,
            () -> installer(cacheRoot).prepare(manifest, "CurrentMod", localJar));

        assertTrue(
            error.getMessage()
                .contains("escapes the runtime"));
        assertFalse(Files.exists(temporaryDirectory.resolve("escaped.txt")));
    }

    @Test
    void differentCheckoutsUseIsolatedRuntimeDirectories() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path firstJar = temporaryDirectory.resolve("checkout-one/build/libs/mod.jar");
        Path secondJar = temporaryDirectory.resolve("checkout-two/build/libs/mod.jar");
        Files.createDirectories(firstJar.getParent());
        Files.createDirectories(secondJar.getParent());
        Files.write(firstJar, bytes("first"));
        Files.write(secondJar, bytes("second"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        Path firstRuntime = installer.prepare(manifest, "CurrentMod", firstJar);
        Path secondRuntime = installer.prepare(manifest, "CurrentMod", secondJar);

        assertNotEquals(firstRuntime, secondRuntime);
        assertEquals("first", Files.readString(firstRuntime.resolve("mods/CurrentMod.jar")));
        assertEquals("second", Files.readString(secondRuntime.resolve("mods/CurrentMod.jar")));
    }

    @Test
    void identicalClientInputsReuseTheCompletedRuntimeWithoutRewritingIt() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path runtime = installer.prepare(manifest, "CurrentMod", localJar);
        Path installedJar = runtime.resolve("mods/CurrentMod.jar");
        Files.setLastModifiedTime(installedJar, FileTime.fromMillis(1234000));
        Path runtimeState = Files.writeString(runtime.resolve("options.txt"), "user state");

        Path preparedAgain = installer.prepare(manifest, "CurrentMod", localJar);

        assertEquals(runtime, preparedAgain);
        assertEquals(
            1234000,
            Files.getLastModifiedTime(installedJar)
                .toMillis());
        assertEquals("user state", Files.readString(runtimeState));
    }

    @Test
    void changedLocalModReusesIdleRuntimeAndKeepsSettings() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path firstRuntime = installer.prepare(manifest, "CurrentMod", localJar);
        Path oldRuntimeState = Files.writeString(firstRuntime.resolve("options.txt"), "old state");

        Files.write(localJar, bytes("second"));
        Path secondRuntime = installer.prepare(manifest, "CurrentMod", localJar);

        assertEquals(firstRuntime, secondRuntime);
        assertEquals("old state", Files.readString(oldRuntimeState));
        assertEquals("second", Files.readString(secondRuntime.resolve("mods/CurrentMod.jar")));
    }

    @Test
    void clientRuntimeUsesOneCombinedIdentityDirectory() throws Exception {
        FullPackManifest manifest = manifest("manifest-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));

        Path runtime = installer(temporaryDirectory.resolve("fullpack")).prepare(manifest, "CurrentMod", localJar);

        assertEquals(
            "client",
            runtime.getParent()
                .getFileName()
                .toString());
    }

    @Test
    void longRunNamesLeaveRoomForNativeLibraries() throws Exception {
        FullPackManifest manifest = manifest("manifest-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        FullPackInstaller installer = installer(cacheRoot);
        String owner = "skin-masterbench-tracy-gc-baseline-java21-one";
        String library = "OpenComputersMod-1.12.65-GTNH-52-libjnlua52-windows-x86_64.dll";

        for (String side : List.of("client", "server")) {
            Path runtime = installer.prepare(manifest, owner, localJar, List.of(), side);
            assertTrue(
                runtime.getFileName()
                    .toString()
                    .matches("[0-9a-z]{3}"));
            String relativeLibrary = cacheRoot.relativize(runtime.resolve(library))
                .toString();
            String nativePath = "\\Device\\HarddiskVolume3\\Users\\Pxx500\\.gradle\\caches\\gtnh\\fullpack\\"
                + relativeLibrary;
            assertTrue(nativePath.length() < 240, nativePath);
        }
    }

    @Test
    void occupiedRuntimeCodesAreNotReusedForAnotherIdentity() throws Exception {
        FullPackManifest manifest = manifest("manifest-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        for (String side : List.of("client", "server")) {
            Path runtime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), side);
            Path identity = runtime.resolveSibling(".identity-" + runtime.getFileName());
            String fullIdentity = Files.readString(identity);
            assertEquals(64, fullIdentity.length());
            Path state = Files.writeString(runtime.resolve("keep.txt"), "running state");
            Files.writeString(identity, "different identity");

            Path next = installer.prepare(manifest, "CurrentMod", localJar, List.of(), side, true);
            assertNotEquals(runtime, next);
            assertEquals("running state", Files.readString(state));
            assertEquals(next, installer.prepare(manifest, "CurrentMod", localJar, List.of(), side));
        }
    }

    @Test
    void distinctOwnersRemainIsolatedEvenWhenTheirSanitizedNamesMatch() throws Exception {
        FullPackManifest manifest = manifest("manifest-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        Path first = installer.prepare(manifest, "run/one", localJar);
        Path second = installer.prepare(manifest, "run_one", localJar);

        assertNotEquals(first, second);
    }

    @Test
    void concurrentPreparationsAllocateDistinctCodes() throws Exception {
        FullPackManifest manifest = manifest("manifest-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path saves = temporaryDirectory.resolve("checkout/run/fullpack/saves");
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                return installer.prepare(manifest, "first", localJar, List.of(), "client", false, null, saves);
            });
            var second = executor.submit(() -> {
                start.await();
                return installer.prepare(manifest, "second", localJar, List.of(), "client", false, null, saves);
            });
            start.countDown();
            Path firstRuntime = first.get(30, TimeUnit.SECONDS);
            Path secondRuntime = second.get(30, TimeUnit.SECONDS);
            assertNotEquals(firstRuntime, secondRuntime);
            assertTrue(Files.isSameFile(firstRuntime.resolve("saves"), secondRuntime.resolve("saves")));
            assertEquals(
                firstRuntime,
                installer.prepare(manifest, "first", localJar, List.of(), "client", false, null, saves));
            assertEquals(
                secondRuntime,
                installer.prepare(manifest, "second", localJar, List.of(), "client", false, null, saves));
        }
    }

    @Test
    void expiredInactiveClientRuntimeIsRemoved() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path firstRuntime = installer.prepare(manifest, "CurrentMod", localJar);
        Path lastUsed = FullPackCacheCleanup.lastUsed(firstRuntime);
        Files.writeString(lastUsed, "");
        Files.setLastModifiedTime(
            lastUsed,
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofHours(25))));

        installer.prepare(manifest, "AnotherMod", localJar);

        assertFalse(Files.exists(firstRuntime));
    }

    @Test
    void recentlyUsedClientRuntimeIsKept() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path firstRuntime = installer.prepare(manifest, "CurrentMod", localJar);

        Files.write(localJar, bytes("second"));
        installer.prepare(manifest, "CurrentMod", localJar);

        assertTrue(Files.isDirectory(firstRuntime));
    }

    @Test
    void expiredActiveClientRuntimeIsKept() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path firstRuntime = installer.prepare(manifest, "CurrentMod", localJar);
        Path lastUsed = FullPackCacheCleanup.lastUsed(firstRuntime);
        Files.setLastModifiedTime(
            lastUsed,
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofHours(25))));

        Path leasePath = FullPackRuntimeLeaseService.leasePath(firstRuntime);
        try (
            FileChannel channel = FileChannel
                .open(leasePath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            FileLock ignored = channel.lock(0L, Long.MAX_VALUE, true)) {
            Files.write(localJar, bytes("second"));
            installer.prepare(manifest, "CurrentMod", localJar);
        }

        assertTrue(Files.isDirectory(firstRuntime));
    }

    @Test
    void changedManifestUsesANewClientRuntime() throws Exception {
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        Path firstRuntime = installer
            .prepare(manifest("first-manifest", List.of(), List.of(), Map.of()), "CurrentMod", localJar);
        Path secondRuntime = installer
            .prepare(manifest("second-manifest", List.of(), List.of(), Map.of()), "CurrentMod", localJar);

        assertNotEquals(firstRuntime, secondRuntime);
    }

    @Test
    void longSessionGetsAFullRetentionPeriodAfterItEnds() throws Exception {
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        var prepared = installer
            .prepareLeased(manifest, "CurrentMod", localJar, List.of(), "client", false, null, null, null);
        Path runtime = prepared.directory();
        FullPackRuntimeLeaseService lease = new FullPackRuntimeLeaseService() {

            @Override
            public org.gradle.api.services.BuildServiceParameters.None getParameters() {
                return null;
            }
        };
        lease.register(temporaryDirectory.resolve("client.path"), prepared);
        assertEquals(runtime, lease.runtime(temporaryDirectory.resolve("client.path")));
        Files.setLastModifiedTime(
            FullPackCacheCleanup.lastUsed(runtime),
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofHours(25))));

        lease.close();
        installer.prepare(manifest, "AnotherMod", localJar);

        assertTrue(Files.isDirectory(runtime));
        assertTrue(
            Files.getLastModifiedTime(FullPackCacheCleanup.lastUsed(runtime))
                .toInstant()
                .isAfter(
                    Instant.now()
                        .minusSeconds(60)));
    }

    @Test
    void cleanupKeepsServersWithWorldsAndUnrelatedCacheFiles() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("first"));
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        FullPackInstaller installer = installer(cacheRoot);
        Path serverRuntime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "server");
        Files.createDirectories(serverRuntime.resolve("World"));
        Files.writeString(serverRuntime.resolve("World/level.dat"), "save");
        Path serverLastUsed = FullPackCacheCleanup.lastUsed(serverRuntime);
        Files.writeString(serverLastUsed, "");
        Files.setLastModifiedTime(
            serverLastUsed,
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofHours(25))));
        Path cachedAsset = cacheRoot.resolve("objects/cached-asset");
        Files.createDirectories(cachedAsset.getParent());
        Files.writeString(cachedAsset, "cached");

        installer.prepare(manifest, "CurrentMod", localJar);

        assertTrue(Files.isDirectory(serverRuntime));
        assertEquals("cached", Files.readString(cachedAsset));
    }

    @Test
    void changedDependencyOverlayIsReplacedInPlace() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        Path dependencyJar = Files.write(temporaryDirectory.resolve("dependency.jar"), bytes("first"));
        FullPackDependencyOverlayPlanner.Overlay overlay = new FullPackDependencyOverlayPlanner.Overlay(
            "mods/dependency.jar",
            dependencyJar);
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path firstRuntime = installer.prepare(manifest, "CurrentMod", localJar, List.of(overlay));

        Files.write(dependencyJar, bytes("second"));
        Path secondRuntime = installer.prepare(manifest, "CurrentMod", localJar, List.of(overlay));

        assertEquals(firstRuntime, secondRuntime);
        assertEquals("second", Files.readString(secondRuntime.resolve("mods/dependency.jar")));
    }

    @Test
    void failedClientPreparationCanBeRetried() throws Exception {
        FullPackManifest brokenManifest = manifest("same-digest", List.of(), List.of(), Map.of("../outside", "bad"));
        FullPackManifest validManifest = manifest(
            "same-digest",
            List.of(),
            List.of(),
            Map.of("config/generated.cfg", "good"));
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        assertThrows(IllegalArgumentException.class, () -> installer.prepare(brokenManifest, "CurrentMod", localJar));
        Path runtime = installer.prepare(validManifest, "CurrentMod", localJar);

        assertEquals("good", Files.readString(runtime.resolve("config/generated.cfg")));
    }

    @Test
    void installedFilesCannotModifyTheSharedDownloadOrAnotherInstance() throws Exception {
        FullPackManifest.File dailyFile = file("OtherMod", "/other.jar", "mods/other.jar", null);
        FullPackManifest manifest = manifest("same-digest", List.of(dailyFile), List.of(), Map.of());
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        Path cachedFile = cache(cacheRoot, dailyFile, bytes("daily"));
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));

        Path runtime = installer(cacheRoot).prepare(manifest, "CurrentMod", localJar);

        Path other = installer(cacheRoot).prepare(manifest, "AnotherMod", localJar);
        Files.writeString(runtime.resolve("mods/other.jar"), "edited");
        assertEquals("daily", Files.readString(cachedFile));
        assertEquals("daily", Files.readString(other.resolve("mods/other.jar")));
    }

    @Test
    void clientAndServerUseIsolatedRuntimeDirectories() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));

        Path clientRuntime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "client");
        Path serverRuntime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "server");

        assertNotEquals(clientRuntime, serverRuntime);
        assertArrayEquals(bytes("local"), Files.readAllBytes(clientRuntime.resolve("mods/CurrentMod.jar")));
        assertArrayEquals(bytes("local"), Files.readAllBytes(serverRuntime.resolve("mods/CurrentMod.jar")));
    }

    @Test
    void cleanRuntimeRemovesServerStateWithoutClearingSharedCache() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        Path cacheRoot = temporaryDirectory.resolve("fullpack");
        FullPackInstaller installer = installer(cacheRoot);
        Path runtime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "server");
        Files.writeString(runtime.resolve("eula.txt"), "eula=true");
        Files.createDirectories(runtime.resolve("world"));
        Files.writeString(runtime.resolve("world/level.dat"), "old world");
        Path cachedAsset = cacheRoot.resolve("objects/cached-asset");
        Files.createDirectories(cachedAsset.getParent());
        Files.writeString(cachedAsset, "cached");

        Path cleanRuntime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "server", true);

        assertEquals(runtime, cleanRuntime);
        assertFalse(Files.exists(cleanRuntime.resolve("eula.txt")));
        assertFalse(Files.exists(cleanRuntime.resolve("world")));
        assertEquals("cached", Files.readString(cachedAsset));
        assertArrayEquals(bytes("local"), Files.readAllBytes(cleanRuntime.resolve("mods/CurrentMod.jar")));
    }

    @Test
    void serverRuntimePreservesStateByDefault() throws Exception {
        FullPackManifest manifest = manifest("same-digest", List.of(), List.of(), Map.of());
        Path localJar = Files.write(temporaryDirectory.resolve("mod.jar"), bytes("local"));
        FullPackInstaller installer = installer(temporaryDirectory.resolve("fullpack"));
        Path runtime = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "server");
        Files.writeString(runtime.resolve("eula.txt"), "eula=true");
        Files.createDirectories(runtime.resolve("world"));
        Files.writeString(runtime.resolve("world/level.dat"), "world");

        Files.writeString(localJar, "rebuilt");
        Files.writeString(runtime.resolve("server.properties"), "level-name=world");
        Path preparedAgain = installer.prepare(manifest, "CurrentMod", localJar, List.of(), "server");
        assertEquals("rebuilt", Files.readString(preparedAgain.resolve("mods/CurrentMod.jar")));
        assertEquals("level-name=world", Files.readString(preparedAgain.resolve("server.properties")));

        assertEquals(runtime, preparedAgain);
        assertEquals("eula=true", Files.readString(preparedAgain.resolve("eula.txt")));
        assertEquals("world", Files.readString(preparedAgain.resolve("world/level.dat")));
    }

    @Test
    void activeInstallationsStayIsolatedAndSlotsAreReusedAfterRelease() throws Exception {
        var manifest = manifest("pack", List.of(), List.of(), Map.of("config/settings", "default"));
        Path localJar = temporaryDirectory.resolve("mod.jar");
        var installer = installer(temporaryDirectory.resolve("cache"));
        for (String side : List.of("client", "server")) {
            Files.writeString(localJar, "first");
            Path primary;
            Path secondary;
            try (var first = installer
                .prepareLeased(manifest, "Mod", localJar, List.of(), side, false, null, null, null)) {
                primary = first.directory();
                Files.writeString(primary.resolve("config/settings"), "private");
                Files.writeString(localJar, "second");
                try (var second = installer
                    .prepareLeased(manifest, "Mod", localJar, List.of(), side, false, null, null, null)) {
                    secondary = second.directory();
                    assertNotEquals(primary, secondary);
                    assertEquals("first", Files.readString(primary.resolve("mods/Mod.jar")));
                    assertEquals("second", Files.readString(secondary.resolve("mods/Mod.jar")));
                    assertEquals("default", Files.readString(secondary.resolve("config/settings")));
                }
                assertEquals(secondary, installer.prepare(manifest, "Mod", localJar, List.of(), side));
            }
            for (int build = 0; build < 6; build++) {
                Files.writeString(localJar, "build-" + build);
                assertEquals(primary, installer.prepare(manifest, "Mod", localJar, List.of(), side));
                assertEquals("build-" + build, Files.readString(primary.resolve("mods/Mod.jar")));
                assertEquals("private", Files.readString(primary.resolve("config/settings")));
            }
        }
    }

    @Test
    void removingOverlaysRestoresPackJarsWithoutReinstallingConfiguration() throws Exception {
        Path root = temporaryDirectory.resolve("cache");
        var installer = installer(root);
        var archive = archive("/pack.zip", List.of(), false);
        var daily = file("Daily", "/daily.jar", "mods/daily.jar", null);
        cache(root, daily, bytes("daily"));
        cache(root, archive, zip(Map.of("mods/pack.jar", bytes("pack"), "config/test.cfg", bytes("default"))));
        var manifest = manifest("pack", List.of(daily), List.of(archive), Map.of());
        Path jar = Files.writeString(temporaryDirectory.resolve("local.jar"), "local");
        var overlays = List.of("mods/pack.jar", "mods/daily.jar", "mods/extra.jar")
            .stream()
            .map(path -> new FullPackDependencyOverlayPlanner.Overlay(path, jar))
            .toList();
        Path runtime = installer.prepare(manifest, "Mod", jar, overlays);
        Files.writeString(runtime.resolve("config/test.cfg"), "custom");
        assertEquals(runtime, installer.prepare(manifest, "Mod", jar));
        assertEquals("pack", Files.readString(runtime.resolve("mods/pack.jar")));
        assertEquals("daily", Files.readString(runtime.resolve("mods/daily.jar")));
        assertFalse(Files.exists(runtime.resolve("mods/extra.jar")));
        assertEquals("custom", Files.readString(runtime.resolve("config/test.cfg")));
    }

    @Test
    void failedRefreshReleasesLeaseAndLeavesUserStateIntact() throws Exception {
        var manifest = manifest("pack", List.of(), List.of(), Map.of());
        Path jar = Files.writeString(temporaryDirectory.resolve("mod.jar"), "original");
        var installer = installer(temporaryDirectory.resolve("cache"));
        Path runtime = installer.prepare(manifest, "Mod", jar);
        Path settings = Files.writeString(runtime.resolve("options.txt"), "settings");
        var missing = new FullPackDependencyOverlayPlanner.Overlay(
            "mods/extra.jar",
            temporaryDirectory.resolve("missing.jar"));
        assertThrows(IllegalArgumentException.class, () -> installer.prepare(manifest, "Mod", jar, List.of(missing)));
        Files.writeString(jar, "rebuilt");
        assertEquals(runtime, installer.prepare(manifest, "Mod", jar));
        assertEquals("settings", Files.readString(settings));
        assertEquals("rebuilt", Files.readString(runtime.resolve("mods/Mod.jar")));
    }

    @Test
    void eitherSideRetiresIdleInstallationsButNeverAnActiveServer() throws Exception {
        var manifest = manifest("pack", List.of(), List.of(), Map.of());
        Path jar = Files.writeString(temporaryDirectory.resolve("mod.jar"), "local");
        var installer = installer(temporaryDirectory.resolve("cache"));
        var old = FileTime.from(
            Instant.now()
                .minus(Duration.ofHours(25)));
        Path server;
        try (
            var running = installer.prepareLeased(manifest, "Mod", jar, List.of(), "server", false, null, null, null)) {
            server = running.directory();
            Files.setLastModifiedTime(FullPackCacheCleanup.lastUsed(server), old);
            installer.prepare(manifest, "AnotherMod", jar);
            assertTrue(Files.isRegularFile(server.resolve("mods/Mod.jar")));
        }
        assertTrue(
            Files.getLastModifiedTime(FullPackCacheCleanup.lastUsed(server))
                .toInstant()
                .isAfter(
                    Instant.now()
                        .minusSeconds(60)));
        Path client = installer.prepare(manifest, "Mod", jar);
        Files.setLastModifiedTime(FullPackCacheCleanup.lastUsed(server), old);
        Files.setLastModifiedTime(FullPackCacheCleanup.lastUsed(client), old);
        installer.prepare(manifest, "AnotherMod", jar, List.of(), "server");
        for (Path expired : List.of(client, server)) {
            assertFalse(Files.exists(expired));
            assertFalse(Files.exists(FullPackCacheCleanup.lastUsed(expired)));
        }
        assertEquals(server, installer.prepare(manifest, "Mod", jar, List.of(), "server"));
        assertEquals("local", Files.readString(server.resolve("mods/Mod.jar")));
    }

    @Test
    void serversKeepCustomWorldsBackupsAndLinkedDirectories() throws Exception {
        var manifest = manifest("pack", List.of(), List.of(), Map.of());
        Path jar = Files.writeString(temporaryDirectory.resolve("mod.jar"), "local");
        var installer = installer(temporaryDirectory.resolve("cache"));
        Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
        Path data = Files.writeString(outside.resolve("important.txt"), "keep");
        for (String folder : List.of("Custom", "backups", "linked", "other/dimension")) {
            Path server = installer.prepare(manifest, folder, jar, List.of(), "server");
            Path properties = Files.writeString(server.resolve("server.properties"), "level-name=Custom");
            Files.setLastModifiedTime(properties, FileTime.fromMillis(1000));
            if (folder.equals("linked")) FullPackInstaller.connectDirectory(server.resolve(folder), outside);
            else Files.createDirectories(server.resolve(folder));
            if (folder.contains("/")) Files.writeString(
                server.resolve(folder)
                    .resolve("level.dat"),
                "save");
            Files.setLastModifiedTime(
                FullPackCacheCleanup.lastUsed(server),
                FileTime.from(
                    Instant.now()
                        .minus(Duration.ofDays(2))));
            installer.prepare(manifest, "trigger", jar);
            assertTrue(Files.isDirectory(server.resolve(folder)));
            assertEquals("keep", Files.readString(data));
            if (folder.equals("linked")) Files.delete(server.resolve(folder));
        }
    }

    @Test
    void cleanupKeepsServerSettingsEditedAfterInstallationAndUnknownDirectories() throws Exception {
        Path jar = Files.writeString(temporaryDirectory.resolve("mod.jar"), "local");
        var installer = installer(temporaryDirectory.resolve("cache"));
        var pack = manifest("pack", List.of(), List.of(), Map.of("server.properties", "motd=default"));
        Path server = installer.prepare(pack, "Mod", jar, List.of(), "server");
        Path unknown = Files.createDirectories(server.resolveSibling("xyz"));
        Path edited = Files.writeString(server.resolve("server.properties"), "motd=mine");
        FileTime old = FileTime.fromMillis(1000);
        Files.setLastModifiedTime(server.resolve(".gtnh/prepared"), old);
        Files.setLastModifiedTime(FullPackCacheCleanup.lastUsed(server), old);
        Files.setLastModifiedTime(Files.writeString(FullPackCacheCleanup.lastUsed(unknown), ""), old);
        installer.prepare(pack, "trigger", jar);
        assertEquals("motd=mine", Files.readString(edited));
        assertTrue(Files.isDirectory(unknown));
    }

    @Test
    void oldRunCleanupSkipsHeldPreparationLocksAndEditedFiles() throws Exception {
        Path server = Files.createDirectories(temporaryDirectory.resolve("runs/server/000"));
        Path mods = Files.createDirectories(server.resolve("mods"));
        Path properties = Files.writeString(server.resolve("server.properties"), "motd=mine");
        Files.writeString(server.resolveSibling(".identity-000"), "a".repeat(64));
        FileTime old = FileTime.fromMillis(1000);
        Files.setLastModifiedTime(server, old);
        Files.setLastModifiedTime(mods, old);
        Files.setLastModifiedTime(properties, FileTime.fromMillis(5000));
        FullPackCacheCleanup.cleanOldRuns(temporaryDirectory, true, ignored -> {});
        assertTrue(Files.exists(properties));
        Files.setLastModifiedTime(properties, old);
        try (
            var channel = FileChannel
                .open(server.resolveSibling(".prepare-000.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock = channel.lock()) {
            FullPackCacheCleanup.cleanOldRuns(temporaryDirectory, true, ignored -> {});
            assertTrue(Files.exists(properties));
        }
        FullPackCacheCleanup.cleanOldRuns(temporaryDirectory, true, ignored -> {});
        assertFalse(Files.exists(server));
    }

    @Test
    void expiredClientRemovesOnlyTheLinkToPersistentSaves() throws Exception {
        Path jar = Files.writeString(temporaryDirectory.resolve("mod.jar"), "local");
        var installer = installer(temporaryDirectory.resolve("cache"));
        var manifest = manifest("pack", List.of(), List.of(), Map.of());
        Path saves = temporaryDirectory.resolve("saves");
        Path client = installer.prepare(manifest, "Mod", jar, List.of(), "client", false, null, saves);
        Path data = Files.writeString(saves.resolve("world.txt"), "world");
        Files.setLastModifiedTime(
            FullPackCacheCleanup.lastUsed(client),
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofDays(2))));
        installer.prepare(manifest, "trigger", jar);
        assertFalse(Files.exists(client));
        assertEquals("world", Files.readString(data));
    }

    private static FullPackManifest manifest(String digest, List<FullPackManifest.File> files,
        List<FullPackManifest.Archive> archives, Map<String, String> textFiles) {
        return new FullPackManifest(digest, files, archives, textFiles);
    }

    private static FullPackManifest.File file(String owner, String source, String path,
        FullPackManifest.MavenModule maven) {
        return new FullPackManifest.File(
            owner,
            path,
            URI.create("https://example.invalid" + source),
            maven,
            FullPackManifest.Authentication.NONE);
    }

    private static FullPackManifest.Archive archive(String source, List<String> excludes, boolean keepExisting) {
        return new FullPackManifest.Archive(
            URI.create("https://example.invalid" + source),
            excludes,
            keepExisting,
            FullPackManifest.Authentication.NONE);
    }

    private Path cache(Path root, FullPackManifest.Asset asset, byte[] content) throws IOException {
        Path object = new FullPackAssetCache(root, "", new DownloadAction(project), new DownloadAction(project))
            .objectPath(
                asset.url()
                    .toString());
        Files.createDirectories(object.getParent());
        Files.write(object, content);
        return object;
    }

    private FullPackInstaller installer(Path root) {
        return new FullPackInstaller(root, "", new DownloadAction(project), new DownloadAction(project));
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

}
