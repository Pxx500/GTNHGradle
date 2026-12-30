package com.gtnewhorizons.gtnhgradle.fullpack;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.gtnewhorizons.gtnhgradle.runs.MinecraftInstance;

/** Retires idle pack installations under their execution locks. */
final class FullPackCacheCleanup {

    private static final Duration RETENTION = Duration.ofHours(24);
    private static final String LAST_USED = ".last-used-";
    private static final Pattern CODE = Pattern.compile("[0-9a-z]{3}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> DATA = Set.of(
        "world",
        "saves",
        "backups",
        "screenshots",
        "schematics",
        "blueprints",
        "level.dat",
        "level.dat_old",
        "session.lock",
        "playerdata",
        "region");
    private static final List<String> SIDES = List.of("client", "server");

    private FullPackCacheCleanup() {}

    static Path lastUsed(Path runtime) {
        return runtime.resolveSibling(LAST_USED + runtime.getFileName());
    }

    static void recordLastUsed(Path runtime) throws IOException {
        Files.writeString(
            lastUsed(runtime),
            "",
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS);
    }

    static void cleanExpired(Path runs, Path current) {
        if (!directory(runs)) return;
        Instant cutoff = Instant.now()
            .minus(RETENTION);
        for (String side : SIDES) {
            Path root = runs.resolve(side);
            try {
                if (!directory(root)) continue;
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(root, LAST_USED + "???")) {
                    for (Path marker : entries) {
                        String code = marker.getFileName()
                            .toString()
                            .substring(LAST_USED.length());
                        Path runtime = root.resolve(code);
                        if (!CODE.matcher(code)
                            .matches() || runtime.equals(current)) continue;
                        try {
                            if (expired(marker, cutoff)) retire(runtime, cutoff, false, true, ignored -> {});
                        } catch (IOException ignored) {
                            // A later preparation retries busy or inaccessible entries
                        }
                    }
                }
            } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {
                // Cleanup must not prevent a launch
            }
        }
    }

    /** Explicit maintenance for installations without reliable launch timestamps. */
    static void cleanOldRuns(Path cache, boolean apply, Consumer<String> report) throws IOException {
        Path runs = cache.resolve("runs");
        if (!directory(runs)) return;
        Instant cutoff = Instant.now()
            .minus(RETENTION);
        for (Path project : directories(runs)) {
            String name = project.getFileName()
                .toString();
            if (name.equals("server")) {
                for (Path runtime : directories(project)) {
                    if (matches(runtime, CODE) && Files.notExists(lastUsed(runtime), LinkOption.NOFOLLOW_LINKS)) {
                        retire(runtime, cutoff, true, apply, report);
                    }
                }
            }
            if (SIDES.contains(name)) continue;
            for (Path checkout : directories(project)) {
                if (!matches(checkout, DIGEST)) continue;
                for (String side : SIDES) {
                    Path root = checkout.resolve(side);
                    if (!directory(root)) continue;
                    for (Path runtime : directories(root)) {
                        if (matches(runtime, DIGEST)) retire(runtime, cutoff, true, apply, report);
                    }
                }
            }
        }
    }

    private static boolean matches(Path path, Pattern pattern) {
        return pattern.matcher(
            path.getFileName()
                .toString())
            .matches();
    }

    private static List<Path> directories(Path root) throws IOException {
        try (var entries = Files.list(root)) {
            return entries.filter(FullPackCacheCleanup::directory)
                .toList();
        }
    }

    static boolean directory(Path path) {
        try {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isDirectory() && !attrs.isOther() && !attrs.isSymbolicLink();
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean expired(Path marker, Instant cutoff) throws IOException {
        return Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
            && Files.getLastModifiedTime(marker, LinkOption.NOFOLLOW_LINKS)
                .toInstant()
                .isBefore(cutoff);
    }

    private static void retire(Path runtime, Instant cutoff, boolean old, boolean apply, Consumer<String> report)
        throws IOException {
        Path marker = lastUsed(runtime);
        if (matches(runtime, CODE)) {
            Path identity = runtime.resolveSibling(".identity-" + runtime.getFileName());
            if (!Files.isRegularFile(identity, LinkOption.NOFOLLOW_LINKS) || Files.size(identity) != 64
                || !DIGEST.matcher(Files.readString(identity))
                    .matches())
                return;
        }
        Path preparation = runtime.resolveSibling(".prepare-" + runtime.getFileName() + ".lock");
        Path activeFile = FullPackRuntimeLeaseService.leasePath(runtime);
        try (FileChannel active = lockChannel(activeFile, apply);
            var lease = active == null ? null : FullPackInstaller.tryExclusiveLock(active);
            FileChannel preparing = lockChannel(preparation, apply && old);
            var lock = preparing == null ? null : FullPackInstaller.tryExclusiveLock(preparing)) {
            if ((active != null && lease == null) || (preparing != null && lock == null)) {
                report.accept("busy " + runtime);
                return;
            }
            if (!directory(runtime)) return;
            boolean client = runtime.getParent()
                .endsWith("client");
            // Timestamped server slots belong to automatic cleanup even if a launch raced this scan
            boolean untimed = Files.notExists(marker, LinkOption.NOFOLLOW_LINKS);
            boolean eligible = untimed ? old : (!old || matches(runtime, DIGEST)) && expired(marker, cutoff);
            if (!eligible || !safeToRemove(runtime, client, old, cutoff)) {
                report.accept("kept " + runtime);
                return;
            }
            if (apply) {
                deleteRuntime(runtime, client);
                Files.deleteIfExists(marker);
            }
            report.accept((apply ? "removed " : "would remove ") + runtime);
        }
    }

    private static FileChannel lockChannel(Path path, boolean create) throws IOException {
        if (create) {
            return FileChannel
                .open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        }
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        return FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean safeToRemove(Path runtime, boolean client, boolean old, Instant cutoff) throws IOException {
        Path mods = runtime.resolve("mods");
        if (!directory(mods)) return false;
        Path prepared = runtime.resolve(".gtnh/prepared");
        if (!old && (!directory(prepared.getParent()) || !Files.isRegularFile(prepared, LinkOption.NOFOLLOW_LINKS)))
            return false;
        // Older packs finished preparation by installing the local mod and have no completion marker
        FileTime installed = Files.getLastModifiedTime(old ? mods : prepared, LinkOption.NOFOLLOW_LINKS);
        if (!client) {
            Path properties = runtime.resolve("server.properties");
            if (!Files.notExists(properties, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(properties, LinkOption.NOFOLLOW_LINKS)) return false;
            Path world;
            try {
                world = runtime.resolve(MinecraftInstance.serverWorld(runtime))
                    .normalize();
            } catch (IllegalArgumentException invalid) {
                return false;
            }
            if (!world.startsWith(runtime) || !Files.notExists(world, LinkOption.NOFOLLOW_LINKS)) return false;
        }
        var inspection = new SimpleFileVisitor<Path>() {

            boolean safe = true;

            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) {
                return inspect(path, attrs);
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
                return inspect(path, attrs);
            }

            private FileVisitResult inspect(Path path, BasicFileAttributes attrs) {
                if (client && !old
                    && path.equals(runtime.resolve("saves"))
                    && (attrs.isSymbolicLink() || attrs.isOther())) return FileVisitResult.SKIP_SUBTREE;
                String name = path.getFileName()
                    .toString()
                    .toLowerCase(Locale.ROOT);
                boolean edited = (old || !client) && attrs.isRegularFile()
                    && !path.startsWith(mods)
                    && attrs.lastModifiedTime()
                        .compareTo(installed) > 0;
                if (edited || attrs.isOther()
                    || attrs.isSymbolicLink()
                    || DATA.contains(name)
                    || (old && (!attrs.lastModifiedTime()
                        .toInstant()
                        .isBefore(cutoff) || name.equals("logs") || name.equals("options.txt")))) {
                    safe = false;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }
        };
        Files.walkFileTree(runtime, inspection);
        return inspection.safe;
    }

    static void deleteRuntime(Path runtime, boolean client) throws IOException {
        if (!directory(runtime)) return;
        if (client) Files.deleteIfExists(runtime.resolve("saves"));
        // A partial deletion must never be treated as a complete installation on the next launch
        if (directory(runtime.resolve(".gtnh"))) Files.deleteIfExists(runtime.resolve(".gtnh/prepared"));
        MinecraftInstance.delete(runtime);
    }
}
