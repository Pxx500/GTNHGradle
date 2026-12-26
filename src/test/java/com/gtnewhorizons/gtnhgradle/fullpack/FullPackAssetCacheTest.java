package com.gtnewhorizons.gtnhgradle.fullpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.gradle.testfixtures.ProjectBuilder;

import de.undercouch.gradle.tasks.download.DownloadAction;

class FullPackAssetCacheTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void cachedAssetsAreReturnedInManifestOrder() throws Exception {
        FullPackAssetCache cache = cache("");
        FullPackManifest.File first = file("https://example.invalid/first.jar", FullPackManifest.Authentication.NONE);
        FullPackManifest.File second = file("https://example.invalid/second.jar", FullPackManifest.Authentication.NONE);
        Path firstObject = cache.objectPath(
            first.url()
                .toString());
        Path secondObject = cache.objectPath(
            second.url()
                .toString());
        Files.createDirectories(firstObject.getParent());
        Files.createDirectories(secondObject.getParent());
        Files.writeString(firstObject, "first");
        Files.writeString(secondObject, "second");

        List<Path> resolved = cache.resolveAll(List.of(second, first));

        assertEquals(List.of(secondObject, firstObject), resolved);
        assertNotEquals(firstObject, secondObject);
    }

    @Test
    void localAssetsAreResolvedAlongsideCachedDownloads() throws Exception {
        FullPackAssetCache cache = cache("");
        Path local = temporaryDirectory.resolve("GTNH 2.9.0.zip");
        Files.writeString(local, "release archive");
        FullPackManifest.File remote = file("https://example.invalid/mod.jar", FullPackManifest.Authentication.NONE);
        Path cached = cache.objectPath(
            remote.url()
                .toString());
        Files.createDirectories(cached.getParent());
        Files.writeString(cached, "remote mod");
        FullPackManifest.Archive archive = new FullPackManifest.Archive(
            local.toUri(),
            List.of(),
            false,
            FullPackManifest.Authentication.NONE);

        assertEquals(List.of(local, cached), cache.resolveAll(List.of(archive, remote)));
        assertEquals("release archive", Files.readString(local));
    }

    @Test
    void authenticatedAssetWithoutATokenFailsBeforeDownloading() {
        FullPackManifest.File file = file(
            "https://api.github.com/repos/GTNewHorizons/Test/releases/assets/1",
            FullPackManifest.Authentication.GITHUB);

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> cache("").resolve(file));

        assertTrue(
            error.getMessage()
                .contains("configure fullPack.githubToken or GITHUB_TOKEN"));
    }

    @Test
    void sweepOnlyEvictsUnusedDownloadObjects() throws Exception {
        var cache = cache("");
        FullPackManifest.File used = file("https://example.invalid/used", FullPackManifest.Authentication.NONE);
        Path hit = cache.objectPath(
            used.url()
                .toString());
        Path stale = cache.objectPath("https://example.invalid/stale");
        Path recent = cache.objectPath("https://example.invalid/recent");
        Path unrelated = stale.resolveSibling("notes");
        Path local = temporaryDirectory.resolve("local.zip");
        FileTime old = FileTime.from(
            Instant.now()
                .minus(Duration.ofDays(8)));
        for (Path path : List.of(stale, recent, hit, unrelated, local)) {
            Files.createDirectories(path.getParent());
            Files.writeString(path, "data");
            Files.setLastModifiedTime(path, old);
        }
        Files.setLastModifiedTime(
            recent,
            FileTime.from(
                Instant.now()
                    .minus(Duration.ofDays(6))));
        var localAsset = new FullPackManifest.Archive(
            local.toUri(),
            List.of(),
            false,
            FullPackManifest.Authentication.NONE);
        cache.resolveAll(List.of(used, localAsset));
        cache.cleanExpired();
        assertTrue(Files.notExists(stale));
        for (Path kept : List.of(hit, recent, unrelated, local)) assertEquals("data", Files.readString(kept));
        assertTrue(
            Files.getLastModifiedTime(hit)
                .toInstant()
                .isAfter(
                    Instant.now()
                        .minusSeconds(60)));
        assertEquals(
            old.toMillis(),
            Files.getLastModifiedTime(local)
                .toMillis());

        Files.setLastModifiedTime(recent, old);
        cache.cleanExpired();
        assertTrue(Files.exists(recent));
        Files.setLastModifiedTime(
            recent.getParent()
                .getParent()
                .resolve(".last-cleanup"),
            old);
        cache.cleanExpired();
        assertTrue(Files.notExists(recent));
    }

    private FullPackAssetCache cache(String githubToken) {
        var project = ProjectBuilder.builder()
            .build();
        return new FullPackAssetCache(
            temporaryDirectory,
            githubToken,
            new DownloadAction(project),
            new DownloadAction(project));
    }

    private static FullPackManifest.File file(String url, FullPackManifest.Authentication authentication) {
        return new FullPackManifest.File(null, "mods/asset.jar", URI.create(url), null, authentication);
    }
}
