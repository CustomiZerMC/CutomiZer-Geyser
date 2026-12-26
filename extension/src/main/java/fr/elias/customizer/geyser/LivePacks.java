package fr.elias.customizer.geyser;

import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineResourcePacksEvent;
import org.geysermc.geyser.api.pack.*;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.zip.ZipFile;

/** Snapshot committed assets off the network thread. Never mutate the global Geyser registry. */
final class LivePacks implements AutoCloseable {
    // The global registry consults its original codecs on every connection, even
    // after the per-session offer switches to a newer version.
    private static final Set<Path> registryPaths = ConcurrentHashMap.newKeySet();
    private final Path packs, cache;
    private final Consumer<String> log;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "CustomiZer-live-packs");
        thread.setDaemon(true);
        return thread;
    });
    private record State(Properties index, Set<String> owned, Map<String, ResourcePack> files, String profile) {}
    private volatile State current = new State(new Properties(), Set.of(), Map.of(), "");
    private String failure;

    LivePacks(Path packs, Path cache, Consumer<String> log) {
        this.packs = packs.toAbsolutePath().normalize();
        this.cache = cache;
        this.log = log;
    }

    // Geyser may keep its startup codec open for the entire process on Windows.
    // Substitute immutable copies before the registry opens the managed files.
    static void isolate(List<Path> paths, Path directory, Path cache) throws Exception {
        Path packs = directory.toAbsolutePath().normalize();
        Path index = packs.resolveSibling(".customizer-managed.properties");
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) return;
        var manifest = new Properties();
        try (var in = Files.newInputStream(index)) { manifest.load(in); }
        var replacements = new HashMap<Path, Path>();
        for (Path original : paths) {
            var path = original.toAbsolutePath().normalize();
            String name = path.getFileName().toString();
            if (!packs.equals(path.getParent()) || !dynamic(name) || !manifest.containsKey(name)) continue;
            Path copy = snapshot(path, cache, manifest.getProperty(name));
            registryPaths.add(copy.toAbsolutePath().normalize());
            replacements.put(original, copy);
        }
        if (!replacements.isEmpty()) paths.replaceAll(path -> replacements.getOrDefault(path, path));
    }

    /** Same as {@link #isolate(List, Path, Path)} for the packs Geyser already loaded: each managed pack is
     *  swapped for its snapshot copy, keeping the options it was registered with. */
    static void isolate(GeyserDefineResourcePacksEvent event, Path directory, Path cache) throws Exception {
        var loaded = new LinkedHashMap<Path, ResourcePack>();
        for (ResourcePack pack : List.copyOf(event.resourcePacks()))
            if (pack.codec() instanceof PathPackCodec codec) loaded.put(codec.path(), pack);
        var paths = new ArrayList<>(loaded.keySet());
        isolate(paths, directory, cache);
        int i = 0;
        for (var entry : loaded.entrySet()) {
            Path copy = paths.get(i++);
            if (copy.equals(entry.getKey())) continue;
            ResourcePack original = entry.getValue();
            ResourcePackOption<?>[] options = event.options(original.uuid()).toArray(ResourcePackOption<?>[]::new);
            event.unregister(original.uuid());
            event.register(ResourcePack.create(PackCodec.path(copy)), options);
        }
    }

    private static boolean dynamic(String name) {
        return name.matches("(customizer_bedrock_[a-z0-9_]+|mergedpacks)[.]mcpack");
    }

    void start(RemoteBedrock remote) {
        worker.scheduleWithFixedDelay(() -> {
            try {
                refresh();
                if (remote != null && remote.poll()) {
                    log.accept("Remote Bedrock files installed. Restart Geyser for registry changes.");
                    refresh();
                }
                failure = null;
            } catch (Exception ex) {
                if (!ex.toString().equals(failure)) log.accept("Retaining previous Bedrock assets: " + ex);
                failure = ex.toString();
            }
        }, 0, 2, TimeUnit.SECONDS);
    }

    static Path snapshot(Path file, Path cache, String digest) throws IOException, NoSuchAlgorithmException {
        if (!digest.matches("[a-f0-9]{64}") || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid managed pack " + file);
        Files.createDirectories(cache);
        Path dest = cache.resolve(digest + ".mcpack");
        Path temp = Files.createTempFile(cache, "snapshot-", ".tmp");
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file), hash)) {
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            if (!HexFormat.of().formatHex(hash.digest()).equals(digest))
                throw new IOException("Pack checksum mismatch " + file);
            if (Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS) && Files.mismatch(temp, dest) == -1) return dest;
            return Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    void refresh() throws Exception {
        Path index = packs.resolveSibling(".customizer-managed.properties");
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) return;
        var next = new Properties();
        try (var in = Files.newInputStream(index)) { next.load(in); }
        var old = current;
        if (next.equals(old.index)) return;
        var files = new TreeMap<String, ResourcePack>();
        var owned = new HashSet<>(old.owned);
        var ids = new HashSet<UUID>();
        String profile = "";
        for (String name : next.stringPropertyNames()) {
            // Entity definitions and their playback indices stay pinned to the startup catalog.
            if (!dynamic(name)) continue;
            Path path = snapshot(packs.resolve(name), cache, next.getProperty(name));
            var resource = ResourcePack.create(PackCodec.path(path));
            if (!ids.add(resource.uuid())) throw new IOException("Duplicate pack ID " + name);
            files.put(name, resource);
            owned.add(name);
            if (name.equals("customizer_bedrock_shared.mcpack")) {
                try (var zip = new ZipFile(path.toFile())) {
                    var entry = zip.getEntry("customizer/text.properties");
                    if (entry != null && entry.getSize() >= 0 && entry.getSize() <= 524288)
                        try (var in = zip.getInputStream(entry)) {
                            profile = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                        }
                }
            }
        }
        current = new State(next, Set.copyOf(owned), Collections.unmodifiableMap(files), profile);
        log.accept("Prepared " + files.size() + " Bedrock packs for new connections.");
        // Give in-flight transfers a grace period, including across extension restarts.
        if (Files.isDirectory(cache)) try (var paths = Files.list(cache)) {
            for (var p : paths.toList()) {
                String filename = p.getFileName().toString();
                if (filename.matches("[a-f0-9]{64}[.]mcpack") && !next.containsValue(filename.substring(0,64))
                        && !registryPaths.contains(p.toAbsolutePath().normalize())
                        && Files.getLastModifiedTime(p).toMillis() < System.currentTimeMillis() - 86400000L)
                    Files.deleteIfExists(p);
            }
        }
    }

    String offer(SessionLoadResourcePacksEvent event) {
        var state = current;
        if (state.owned.isEmpty()) return "";
        var removed = new ArrayList<ResourcePack>();
        var added = new ArrayList<ResourcePack>();
        try {
            for (var existing : List.copyOf(event.resourcePacks())) {
                if (existing.codec() instanceof PathPackCodec codec) {
                    var path = codec.path().toAbsolutePath().normalize();
                    String name = path.getFileName().toString();
                    boolean snapshot = cache.toAbsolutePath().normalize().equals(path.getParent())
                            && name.matches("[a-f0-9]{64}[.]mcpack");
                    if (snapshot || (packs.equals(path.getParent()) && state.owned.contains(name))) {
                        if (!event.unregister(existing.uuid())) throw new IllegalStateException("Could not replace " + path);
                        removed.add(existing);
                    }
                }
            }
            for (var resource : state.files.values()) {
                if (!event.register(resource)) throw new IllegalStateException("Conflicting pack " + resource.uuid());
                added.add(resource);
            }
            return state.profile;
        } catch (RuntimeException error) {
            for (var resource : added) event.unregister(resource.uuid());
            for (var resource : removed) event.register(resource);
            log.accept("Cannot offer live Bedrock packs: " + error);
            return "";
        }
    }

    public void close() { worker.shutdownNow(); }
}
