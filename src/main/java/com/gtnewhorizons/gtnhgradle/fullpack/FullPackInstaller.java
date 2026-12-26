package com.gtnewhorizons.gtnhgradle.fullpack;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.gtnewhorizons.gtnhgradle.runs.MinecraftRuns;

import de.undercouch.gradle.tasks.download.DownloadAction;

/** Prepares an isolated client or server installation for the lifetime of a launch. */
public final class FullPackInstaller {

    private static final Duration CLIENT_RUNTIME_RETENTION = Duration.ofHours(24);
    private static final int CLIENT_METADATA_DEPTH = 2;
    private static final String LAST_USED_PREFIX = ".last-used-";

    private final Path root;
    private final FullPackAssetCache assetCache;

    public FullPackInstaller(Path root, String githubToken, DownloadAction publicDownload,
        DownloadAction githubDownload) {
        this.root = root;
        this.assetCache = new FullPackAssetCache(root, githubToken, publicDownload, githubDownload);
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar) {
        return prepare(manifest, currentOwner, currentModJar, List.of());
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays) {
        return prepare(manifest, currentOwner, currentModJar, dependencyOverlays, "client");
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, String runtimeDirectoryName) {
        return prepare(manifest, currentOwner, currentModJar, dependencyOverlays, runtimeDirectoryName, false);
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, String runtimeDirectoryName,
        boolean cleanRuntime) {
        return prepare(
            manifest,
            currentOwner,
            currentModJar,
            dependencyOverlays,
            runtimeDirectoryName,
            cleanRuntime,
            null);
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, String runtimeDirectoryName,
        boolean cleanRuntime, Path clientOptionsOverrides) {
        return prepare(
            manifest,
            currentOwner,
            currentModJar,
            dependencyOverlays,
            runtimeDirectoryName,
            cleanRuntime,
            clientOptionsOverrides,
            null);
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, String runtimeDirectoryName,
        boolean cleanRuntime, Path clientOptionsOverrides, Path savesDirectory) {
        return prepare(
            manifest,
            currentOwner,
            currentModJar,
            dependencyOverlays,
            runtimeDirectoryName,
            cleanRuntime,
            clientOptionsOverrides,
            savesDirectory,
            null);
    }

    public Path prepare(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, String runtimeDirectoryName,
        boolean cleanRuntime, Path clientOptionsOverrides, Path savesDirectory, Path runDirectory) {
        try (var prepared = prepareLeased(
            manifest,
            currentOwner,
            currentModJar,
            dependencyOverlays,
            runtimeDirectoryName,
            cleanRuntime,
            clientOptionsOverrides,
            savesDirectory,
            runDirectory)) {
            return prepared.directory();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare full-pack runtime", e);
        }
    }

    record PreparedRuntime(Path directory, FileChannel channel, boolean client) implements Closeable {

        @Override
        public void close() throws IOException {
            if (channel == null || !channel.isOpen()) return;
            try (channel) {
                if (client) recordLastUsed(directory);
            }
        }
    }

    PreparedRuntime prepareLeased(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, String runtimeDirectoryName,
        boolean cleanRuntime, Path clientOptionsOverrides, Path savesDirectory, Path runDirectory) throws IOException {
        if (currentOwner == null || currentOwner.isBlank()) {
            throw new IllegalArgumentException("Current full-pack asset owner is required");
        }
        if (!Files.isRegularFile(currentModJar)) {
            throw new IllegalArgumentException("Current mod JAR does not exist: " + currentModJar);
        }

        final Path runsRoot = root.resolve("runs")
            .toAbsolutePath()
            .normalize();
        final boolean client = "client".equals(runtimeDirectoryName);
        if (runDirectory != null) {
            Path runtime = runDirectory.toAbsolutePath()
                .normalize();
            Files.createDirectories(runtime);
            try (var entries = Files.list(runtime)) {
                if (entries.findAny()
                    .isPresent()) {
                    throw new IllegalArgumentException("runDir must be a new or empty game directory: " + runtime);
                }
            }
            materialize(manifest, currentOwner, currentModJar, dependencyOverlays, runtime);
            if (client) {
                applyClientOptionsOverrides(runtime, clientOptionsOverrides);
                MinecraftRuns.disableExitConfirmation(runtime);
            }
            return new PreparedRuntime(runtime, null, client);
        }
        final String identity = FullPackAssetCache.sha256(
            currentOwner.length() + ":"
                + currentOwner
                + "\n"
                + checkoutKey(currentModJar)
                + "\n"
                + manifest.digest()
                + "\n"
                + (client && savesDirectory != null ? "\nsaves:" + savesDirectory.toAbsolutePath()
                    .normalize() : ""));
        final Path sideRoot = resolveInside(runsRoot, sanitize(runtimeDirectoryName));
        Files.createDirectories(sideRoot);
        for (int slot = 0;; slot++) {
            final Path runtime = selectRuntime(
                sideRoot,
                slot == 0 ? identity : FullPackAssetCache.sha256(identity + "\n" + slot));
            final FileChannel channel = FileChannel.open(
                FullPackRuntimeLeaseService.leasePath(runtime),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
            try {
                if (tryExclusiveLock(channel) == null) {
                    channel.close();
                    continue;
                }
                if (cleanRuntime) {
                    if (client) deleteClientRuntime(runtime);
                    else deleteRuntime(runtime);
                }
                Files.createDirectories(runtime);
                Path prepared = runtime.resolve(".gtnh/prepared");
                if (Files.isRegularFile(prepared)) {
                    refreshMods(manifest, currentOwner, currentModJar, dependencyOverlays, runtime, prepared);
                } else {
                    materialize(manifest, currentOwner, currentModJar, dependencyOverlays, runtime);
                    Files.createDirectories(prepared.getParent());
                    writeOverlays(prepared, dependencyOverlays);
                }
                if (client) {
                    if (savesDirectory != null) connectDirectory(runtime.resolve("saves"), savesDirectory);
                    applyClientOptionsOverrides(runtime, clientOptionsOverrides);
                    recordLastUsed(runtime);
                    cleanupExpiredClients(runsRoot, runtime);
                }
                return new PreparedRuntime(runtime, channel, client);
            } catch (IOException | RuntimeException | Error failure) {
                try (channel) {
                    throw failure;
                }
            }
        }
    }

    public static synchronized Path selectRuntime(Path sideRoot, String identity) throws IOException {
        try (
            FileChannel channel = FileChannel
                .open(sideRoot.resolve(".allocate.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var ignored = channel.lock()) {
            final Set<String> allocated = new HashSet<>();
            try (var entries = Files.newDirectoryStream(sideRoot, ".identity-???")) {
                for (Path metadata : entries) {
                    final String code = metadata.getFileName()
                        .toString()
                        .substring(".identity-".length());
                    if (!code.matches("[0-9a-z]{3}")) {
                        continue;
                    }
                    allocated.add(code);
                    if (Files.readString(metadata, StandardCharsets.UTF_8)
                        .equals(identity)) {
                        return sideRoot.resolve(code);
                    }
                }
            }
            for (int index = 0; index < 36 * 36 * 36; index++) {
                final String number = Integer.toString(index, 36);
                final String code = "000".substring(number.length()) + number;
                if (!allocated.contains(code)) {
                    Files.writeString(
                        sideRoot.resolve(".identity-" + code),
                        identity,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW);
                    return sideRoot.resolve(code);
                }
            }
            throw new IllegalStateException("No free full-pack runtime codes in " + sideRoot);
        }
    }

    static Path lastUsedPath(Path runtime) {
        return runtime.resolveSibling(LAST_USED_PREFIX + runtime.getFileName());
    }

    static void recordLastUsed(Path runtime) throws IOException {
        Files.writeString(
            lastUsedPath(runtime),
            "",
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void cleanupExpiredClients(Path runsRoot, Path currentRuntime) {
        final Instant cutoff = Instant.now()
            .minus(CLIENT_RUNTIME_RETENTION);
        try (var paths = Files.find(
            runsRoot,
            CLIENT_METADATA_DEPTH,
            (path, attributes) -> attributes.isRegularFile() && path.getFileName()
                .toString()
                .startsWith(LAST_USED_PREFIX))) {
            for (Path lastUsed : paths.toList()) {
                cleanupExpiredClient(lastUsed, currentRuntime, cutoff);
            }
        } catch (IOException ignored) {
            // Cleanup is retried by the next client preparation.
        }
    }

    private static void cleanupExpiredClient(Path lastUsed, Path currentRuntime, Instant cutoff) {
        final String fileName = lastUsed.getFileName()
            .toString();
        final String runtimeDigest = fileName.substring(LAST_USED_PREFIX.length());
        if (!runtimeDigest.matches("[0-9a-z]{3}") || !lastUsed.getParent()
            .endsWith("client")) {
            return;
        }
        final Path runtime = lastUsed.resolveSibling(runtimeDigest);
        try {
            if (runtime.equals(currentRuntime) || !Files.getLastModifiedTime(lastUsed)
                .toInstant()
                .isBefore(cutoff)) {
                return;
            }
            if (!Files.isDirectory(runtime)) {
                Files.deleteIfExists(lastUsed);
                return;
            }
            final Path leaseFile = FullPackRuntimeLeaseService.leasePath(runtime);
            try (
                FileChannel channel = FileChannel
                    .open(leaseFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                var lease = tryExclusiveLock(channel)) {
                if (lease == null || !Files.getLastModifiedTime(lastUsed)
                    .toInstant()
                    .isBefore(cutoff)) {
                    return;
                }
                deleteClientRuntime(runtime);
                Files.deleteIfExists(lastUsed);
            }
        } catch (IOException ignored) {
            // Cleanup is retried by the next client preparation.
        }
    }

    private static java.nio.channels.FileLock tryExclusiveLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException ignored) {
            return null;
        }
    }

    private void materialize(FullPackManifest manifest, String currentOwner, Path currentModJar,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays, Path runtime) throws IOException {
        final Set<String> overlayPaths = new HashSet<>();
        dependencyOverlays.forEach(overlay -> overlayPaths.add(overlay.manifestPath()));
        installPack(manifest, currentOwner, runtime, overlayPaths, path -> true);
        installDependencyOverlays(runtime, dependencyOverlays);
        installTextFiles(runtime, manifest.textFiles());
        installJar(currentModJar, resolveInside(runtime, localJarPath(manifest, currentOwner)));
    }

    private static String localJarPath(FullPackManifest manifest, String currentOwner) {
        return manifest.files()
            .stream()
            .filter(file -> currentOwner.equalsIgnoreCase(file.owner()))
            .map(FullPackManifest.File::path)
            .findFirst()
            .orElse("mods/" + sanitize(currentOwner) + ".jar");
    }

    private void installPack(FullPackManifest manifest, String currentOwner, Path runtime, Set<String> overlayPaths,
        Predicate<String> include) throws IOException {
        final List<FullPackManifest.File> files = manifest.files()
            .stream()
            .filter(
                file -> file.owner() == null || !file.owner()
                    .equalsIgnoreCase(currentOwner))
            .filter(file -> include.test(file.path()) && !overlayPaths.contains(file.path()))
            .toList();
        final List<FullPackManifest.Asset> assets = new ArrayList<>(files);
        assets.addAll(manifest.archives());
        final List<Path> sources = assetCache.resolveAll(assets);
        for (int i = 0; i < files.size(); i++) {
            final FullPackManifest.File file = files.get(i);
            final Path source = sources.get(i);
            final Path destination = resolveInside(runtime, file.path());
            Files.createDirectories(destination.getParent());
            // The download is shared, but a game can write to any installed file
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
        for (int i = 0; i < manifest.archives()
            .size(); i++) {
            final FullPackManifest.Archive archive = manifest.archives()
                .get(i);
            extractZip(sources.get(files.size() + i), runtime, archive.exclude(), archive.keepExisting(), include);
        }
    }

    private static void writeOverlays(Path prepared, List<FullPackDependencyOverlayPlanner.Overlay> overlays)
        throws IOException {
        Path tmp = Files.createTempFile(prepared.getParent(), "overlays-", ".tmp");
        try {
            Files.write(
                tmp,
                overlays.stream()
                    .map(FullPackDependencyOverlayPlanner.Overlay::manifestPath)
                    .toList());
            Files.move(tmp, prepared, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void refreshMods(FullPackManifest manifest, String owner, Path localJar,
        List<FullPackDependencyOverlayPlanner.Overlay> overlays, Path runtime, Path prepared) throws IOException {
        Set<String> previous = new HashSet<>(Files.readAllLines(prepared));
        Set<String> current = new HashSet<>();
        overlays.forEach(overlay -> current.add(overlay.manifestPath()));
        if (!previous.equals(current)) {
            previous.removeAll(current);
            if (!previous.isEmpty()) {
                // Restore only the files hidden by removed overlays. Keep the rest of the instance intact
                for (String path : previous) {
                    Path target = resolveInside(runtime, path);
                    boolean runtimeMod = target.getParent()
                        .equals(runtime.resolve("mods"));
                    boolean declared = manifest.files()
                        .stream()
                        .anyMatch(
                            file -> file.path()
                                .equals(path));
                    if ((!runtimeMod && !declared) || !path.toLowerCase(java.util.Locale.ROOT)
                        .endsWith(".jar")
                        || (Files.exists(target.getParent()) && !target.getParent()
                            .toRealPath()
                            .startsWith(runtime.toRealPath()))) {
                        throw new IOException("Invalid full-pack overlay destination: " + path);
                    }
                    Files.deleteIfExists(target);
                }
                installPack(manifest, owner, runtime, current, previous::contains);
            }
            writeOverlays(prepared, overlays);
        }
        installDependencyOverlays(runtime, overlays);
        installJar(localJar, resolveInside(runtime, localJarPath(manifest, owner)));
    }

    private static void installJar(Path source, Path destination) throws IOException {
        if (Files.isRegularFile(destination) && Files.mismatch(source, destination) == -1) return;
        Files.createDirectories(destination.getParent());
        Path tmp = Files.createTempFile(destination.getParent(), "mod-", ".tmp");
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, destination, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void deleteClientRuntime(Path runtime) throws IOException {
        // Remove the connection, not the checkout's worlds. A nonempty real saves directory stops cleanup.
        Files.deleteIfExists(runtime.resolve("saves"));
        deleteRuntime(runtime);
    }

    private static void deleteRuntime(Path runtime) throws IOException {
        if (!Files.exists(runtime)) {
            return;
        }
        try (var paths = Files.walk(runtime)) {
            for (Path path : paths.sorted(Comparator.reverseOrder())
                .toList()) {
                Files.delete(path);
            }
        }
    }

    /** Connects a runtime directory to persistent game data without moving the original files. */
    public static void connectDirectory(Path link, Path directory) throws IOException {
        final Path target = directory.toAbsolutePath()
            .normalize();
        Files.createDirectories(target);
        Files.createDirectories(link.getParent());
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSameFile(link, target)) {
                throw new IOException("Full-pack saves path already exists: " + link);
            }
            return;
        }
        if (!System.getProperty("os.name")
            .startsWith("Windows")) {
            Files.createSymbolicLink(link, target);
            return;
        }
        final ProcessBuilder command = new ProcessBuilder(
            "cmd.exe",
            "/d",
            "/v:off",
            "/c",
            "mklink /J \"%GTNH_SAVES_LINK%\" \"%GTNH_SAVES_TARGET%\"").redirectErrorStream(true);
        command.environment()
            .put("GTNH_SAVES_LINK", link.toString());
        command.environment()
            .put("GTNH_SAVES_TARGET", target.toString());
        final Process process = command.start();
        final String output = new String(
            process.getInputStream()
                .readAllBytes(),
            StandardCharsets.UTF_8);
        try {
            if (process.waitFor() != 0) {
                throw new IOException("Failed to connect full-pack saves: " + output.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread()
                .interrupt();
            throw new IOException("Interrupted while connecting full-pack saves", e);
        }
    }

    private static void installDependencyOverlays(Path runtime,
        List<FullPackDependencyOverlayPlanner.Overlay> dependencyOverlays) throws IOException {
        for (FullPackDependencyOverlayPlanner.Overlay overlay : dependencyOverlays) {
            if (!Files.isRegularFile(overlay.source())) {
                throw new IllegalArgumentException(
                    "Full-pack dependency overlay JAR does not exist: " + overlay.source());
            }
            installJar(overlay.source(), resolveInside(runtime, overlay.manifestPath()));
        }
    }

    private static void installTextFiles(Path runtime, Map<String, String> textFiles) throws IOException {
        for (Map.Entry<String, String> textFile : textFiles.entrySet()) {
            final Path destination = resolveInside(runtime, textFile.getKey());
            Files.createDirectories(destination.getParent());
            Files.writeString(destination, textFile.getValue(), StandardCharsets.UTF_8);
        }
    }

    private static void applyClientOptionsOverrides(Path runtime, Path source) throws IOException {
        if (source == null) {
            return;
        }
        if (!Files.exists(source)) {
            Files.createDirectories(source.getParent());
            try (InputStream defaults = FullPackInstaller.class
                .getResourceAsStream("/fullpack/client-options.defaults")) {
                try {
                    Files.copy(defaults, source);
                } catch (FileAlreadyExistsException ignored) {
                    // Another full-pack run created the same user settings file.
                }
            }
        }
        final List<String> settings = new ArrayList<>();
        for (String line : Files.readAllLines(source, StandardCharsets.UTF_8)) {
            final String setting = line.strip();
            if (setting.isEmpty()) {
                continue;
            }
            if (setting.indexOf(':') < 1) {
                throw new IllegalArgumentException("Invalid full-pack option in " + source + ": " + setting);
            }
            settings.add(setting);
        }
        mergeClientOptions(runtime, settings);
    }

    private static void mergeClientOptions(Path runtime, List<String> settings) throws IOException {
        if (settings.isEmpty()) {
            return;
        }
        final Map<String, String> replacements = new LinkedHashMap<>();
        for (String setting : settings) {
            replacements.put(setting.substring(0, setting.indexOf(':')), setting);
        }
        final Path options = runtime.resolve("options.txt");
        final List<String> original = Files.isRegularFile(options) ? Files.readAllLines(options, StandardCharsets.UTF_8)
            : List.of();
        final List<String> lines = new ArrayList<>(original);
        for (int i = 0; i < lines.size(); i++) {
            final String line = lines.get(i);
            final int separator = line.indexOf(':');
            if (separator < 0) {
                continue;
            }
            final String key = line.substring(0, separator);
            final String replacement = replacements.remove(key);
            if (replacement != null) {
                lines.set(i, replacement);
            }
        }
        lines.addAll(replacements.values());
        if (lines.equals(original)) {
            return;
        }

        final Path replacement = Files.createTempFile(runtime, "options-", ".tmp");
        try {
            Files.write(replacement, lines, StandardCharsets.UTF_8);
            Files.move(replacement, options, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(replacement);
        }
    }

    private static void extractZip(Path source, Path destinationRoot, Iterable<String> exclusions, boolean keepExisting,
        Predicate<String> include) throws IOException {
        Files.createDirectories(destinationRoot);
        final Set<String> excluded = new HashSet<>();
        exclusions.forEach(excluded::add);
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(source))) {
            ZipEntry zipEntry;
            while ((zipEntry = zip.getNextEntry()) != null) {
                final String name = zipEntry.getName();
                final Path destination = resolveZipEntry(destinationRoot, name);
                final String canonicalName = destinationRoot.relativize(destination)
                    .toString()
                    .replace('\\', '/');
                if (!include.test(canonicalName) || isExcluded(canonicalName, excluded)
                    || keepExisting && Files.exists(destination)) {
                    continue;
                }
                if (zipEntry.isDirectory()) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(zip, destination, StandardCopyOption.REPLACE_EXISTING);
                }
                zip.closeEntry();
            }
        }
    }

    private static boolean isExcluded(String path, Set<String> exclusions) {
        for (String excluded : exclusions) {
            if (path.equals(excluded) || path.startsWith(excluded + "/")) {
                return true;
            }
        }
        return false;
    }

    private static Path resolveZipEntry(Path destinationRoot, String name) {
        if (name == null || name.isBlank() || name.startsWith("/") || name.contains("\\")) {
            throw new IllegalArgumentException("Full-pack ZIP contains an unsafe path: " + name);
        }
        final Path destination = destinationRoot.resolve(name)
            .normalize();
        if (!destination.startsWith(destinationRoot)) {
            throw new IllegalArgumentException("Full-pack ZIP entry escapes the runtime: " + name);
        }
        return destination;
    }

    private static Path resolveInside(Path root, String relativePath) {
        final Path resolved = root.resolve(relativePath)
            .normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("Full-pack destination escapes the runtime: " + relativePath);
        }
        return resolved;
    }

    private static String sanitize(String value) {
        final String sanitized = value.replaceAll("[^A-Za-z0-9._-]", "_");
        if (sanitized.isBlank() || sanitized.equals(".") || sanitized.equals("..")) {
            throw new IllegalArgumentException("Current full-pack asset owner cannot identify a runtime directory");
        }
        return sanitized;
    }

    private static String checkoutKey(Path currentModJar) {
        final Path checkoutOutput = currentModJar.toAbsolutePath()
            .normalize()
            .getParent();
        return FullPackAssetCache.sha256(checkoutOutput.toString());
    }
}
