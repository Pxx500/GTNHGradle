package com.gtnewhorizons.gtnhgradle.fullpack;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

import de.undercouch.gradle.tasks.download.DownloadAction;

/** Resolves local assets and caches remote assets by URL. */
public final class FullPackAssetCache {

    private static final Duration RETENTION = Duration.ofDays(7);
    private static final Pattern SHARD = Pattern.compile("[0-9a-f]{2}");
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{62}");
    private static final int HASH_BUFFER_SIZE = 8192;

    private final Path root;
    private final String githubToken;
    private final DownloadAction publicDownload;
    private final DownloadAction githubDownload;

    public FullPackAssetCache(Path root, String githubToken, DownloadAction publicDownload,
        DownloadAction githubDownload) {
        this.root = root;
        this.githubToken = githubToken == null ? "" : githubToken.trim();
        this.publicDownload = publicDownload;
        this.githubDownload = githubDownload;
    }

    public Path resolve(FullPackManifest.Asset asset) {
        return resolveAll(List.of(asset)).get(0);
    }

    public List<Path> resolveAll(List<? extends FullPackManifest.Asset> assets) {
        if (assets.isEmpty()) {
            return List.of();
        }

        final var remote = assets.stream()
            .filter(
                asset -> !"file".equalsIgnoreCase(
                    asset.url()
                        .getScheme()))
            .toList();
        final List<? extends FullPackManifest.Asset> missingAssets = remote.isEmpty() ? List.of() : missing(remote);
        final List<? extends FullPackManifest.Asset> githubAssets = missingAssets.stream()
            .filter(asset -> asset.authentication() == FullPackManifest.Authentication.GITHUB)
            .toList();
        if (!githubAssets.isEmpty() && githubToken.isBlank()) {
            throw new IllegalStateException(
                "GitHub authentication required for full-pack asset " + githubAssets.get(0)
                    .url() + "; configure fullPack.githubToken or GITHUB_TOKEN");
        }

        download(
            missingAssets.stream()
                .filter(asset -> asset.authentication() == FullPackManifest.Authentication.NONE)
                .toList(),
            Map.of(),
            publicDownload);
        download(
            githubAssets,
            Map.of(
                "Accept",
                "application/octet-stream",
                "Authorization",
                "Bearer " + githubToken,
                "X-GitHub-Api-Version",
                "2022-11-28"),
            githubDownload);
        return assets.stream()
            .map(
                asset -> "file".equalsIgnoreCase(
                    asset.url()
                        .getScheme()) ? Path.of(asset.url())
                            : objectPath(
                                asset.url()
                                    .toString()))
            .toList();
    }

    // Serialize the lookup and timestamp refresh with eviction, never the network download
    private List<? extends FullPackManifest.Asset> missing(List<? extends FullPackManifest.Asset> remote) {
        try {
            Files.createDirectories(root);
            synchronized (FullPackAssetCache.class) {
                try (FileChannel channel = maintenanceChannel(); var ignored = channel.lock()) {
                    FileTime now = FileTime.from(Instant.now());
                    var missing = new ArrayList<FullPackManifest.Asset>();
                    for (var asset : remote) {
                        Path object = objectPath(
                            asset.url()
                                .toString());
                        if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
                            Files.setLastModifiedTime(object, now);
                        } else {
                            missing.add(asset);
                        }
                    }
                    return missing;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to check cached full-pack assets", e);
        }
    }

    private FileChannel maintenanceChannel() throws IOException {
        return FileChannel.open(
            root.resolve(".objects.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
    }

    void cleanExpired() {
        Path objects = root.resolve("objects/sha256");
        if (!FullPackCacheCleanup.directory(root.resolve("objects")) || !FullPackCacheCleanup.directory(objects))
            return;
        Instant now = Instant.now();
        Path sweep = objects.resolve(".last-cleanup");
        synchronized (FullPackAssetCache.class) {
            try (FileChannel channel = maintenanceChannel(); var lock = FullPackInstaller.tryExclusiveLock(channel)) {
                if (lock == null || (Files.exists(sweep, LinkOption.NOFOLLOW_LINKS)
                    && Files.getLastModifiedTime(sweep, LinkOption.NOFOLLOW_LINKS)
                        .toInstant()
                        .isAfter(now.minus(Duration.ofHours(24)))))
                    return;
                evictUnusedObjects(objects, now.minus(RETENTION));
                Files.writeString(
                    sweep,
                    "",
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {
                // A failed sweep can be retried on the next launch
            }
        }
    }

    private static void evictUnusedObjects(Path objects, Instant cutoff) throws IOException {
        try (var shards = Files.newDirectoryStream(objects, "??")) {
            for (Path shard : shards) {
                if (!SHARD.matcher(
                    shard.getFileName()
                        .toString())
                    .matches() || !FullPackCacheCleanup.directory(shard)) continue;
                try (var entries = Files.newDirectoryStream(shard)) {
                    for (Path file : entries) {
                        if (OBJECT.matcher(
                            file.getFileName()
                                .toString())
                            .matches() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS)
                                .toInstant()
                                .isBefore(cutoff)) {
                            Files.deleteIfExists(file);
                        }
                    }
                }
            }
        }
    }

    private void download(List<? extends FullPackManifest.Asset> assets, Map<String, String> headers,
        DownloadAction download) {
        final List<URI> urls = assets.stream()
            .map(FullPackManifest.Asset::url)
            .distinct()
            .toList();
        if (urls.isEmpty()) {
            return;
        }

        final Path objects = root.resolve("objects")
            .resolve("sha256");
        try {
            Files.createDirectories(objects);
            download.src(urls);
            if (urls.size() == 1) {
                download.dest(
                    objectPath(
                        urls.get(0)
                            .toString())
                        .toFile());
            } else {
                download.dest(objects.toFile());
                download.eachFile(
                    details -> details.setPath(
                        objectRelativePath(
                            details.getSourceURL()
                                .toString())));
            }
            download.header("User-Agent", "GTNHGradle-fullpack");
            download.headers(headers);
            download.connectTimeout(30_000);
            download.readTimeout(15 * 60_000);
            download.overwrite(false);
            download.tempAndMove(true);
            download.execute()
                .get();
            FileTime now = FileTime.from(Instant.now());
            for (URI url : urls) Files.setLastModifiedTime(objectPath(url.toString()), now);
        } catch (InterruptedException e) {
            Thread.currentThread()
                .interrupt();
            throw new IllegalStateException("Interrupted while downloading full-pack assets", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("Failed to download full-pack assets", e.getCause());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to cache full-pack assets", e);
        }
    }

    Path objectPath(String url) {
        return root.resolve("objects")
            .resolve("sha256")
            .resolve(objectRelativePath(url));
    }

    private static String objectRelativePath(String url) {
        final String key = sha256(url);
        return key.substring(0, 2) + "/" + key.substring(2);
    }

    public static String sha256(String value) {
        final MessageDigest digest = sha256Digest();
        return java.util.HexFormat.of()
            .formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    public static String sha256(Path path) throws IOException {
        final MessageDigest digest = sha256Digest();
        try (var input = Files.newInputStream(path)) {
            final byte[] buffer = new byte[HASH_BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return java.util.HexFormat.of()
            .formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
