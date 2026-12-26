package fr.elias.customiZer.api.bedrock;

import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;

/** Transactional file installation shared by local Paper and remote Geyser deployments. */
public final class ManagedBedrockFiles {
    private ManagedBedrockFiles() {}
    public static final String INDEX = ".customizer-managed.properties";
    /** Where an installed file CustomiZer did not write, or one edited since, is kept before replacement. */
    public static final String REPLACED = ".customizer-replaced";

    public static boolean mapping(String name) {
        return name.equals("customizer_blocks_combined.json") || name.matches("customizer_items_[a-z0-9_]+[.]json");
    }

    public static boolean pack(String name) {
        return name.equals("mergedpacks.mcpack") || name.equals("customizer_entities.mcpack")
                || name.matches("customizer_bedrock_[a-z0-9_]+[.]mcpack");
    }

    private static boolean exportFile(String name) {
        return pack(name) || mapping(name) || name.matches("customizer_blocks_[a-z0-9_]+[.]json")
                || name.equals("all_mcpacks.zip") || name.equals("all_mappings.zip")
                || name.equals(".export-report.properties");
    }

    private static Path target(Path root, String name, boolean install) throws IOException {
        if (!exportFile(name) || (install && !mapping(name) && !pack(name)))
            throw new IOException("Unexpected managed filename: " + name);
        Path dir = install ? root.resolve(pack(name) ? "packs" : "custom_mappings") : root;
        if (Files.isSymbolicLink(dir)) throw new IOException("Refusing linked directory " + dir);
        Files.createDirectories(dir);
        return dir.resolve(name);
    }

    /** Preflight the entire set, then replace files with rollback on I/O failure. */
    public static boolean publish(Path stage, Path root, boolean install, BooleanSupplier current) throws IOException {
        return publish(stage, root, install, current, new Properties());
    }

    public static boolean publish(Path stage, Path root, boolean install, BooleanSupplier current, Properties previous) throws IOException {
        return publish(stage, root, install, current, previous, notice -> {});
    }

    /**
     * As {@link #publish(Path, Path, boolean, BooleanSupplier, Properties)}. An installed file this
     * export did not write (a manual copy of an older export) or one edited since is copied to
     * {@value #REPLACED} first, reported through {@code notice}, and then replaced; one with a
     * CustomiZer name that the export no longer produces is moved there the same way.
     */
    public static boolean publish(Path stage, Path root, boolean install, BooleanSupplier current, Properties previous,
                                  java.util.function.Consumer<String> notice) throws IOException {
        if (Files.isSymbolicLink(root)) throw new IOException("Refusing linked directory " + root);
        Files.createDirectories(root);
        Path index = root.resolve(INDEX);
        if (Files.isSymbolicLink(index)) throw new IOException("Refusing linked index " + index);
        Properties next = new Properties();
        if (Files.exists(index)) try (var in = Files.newInputStream(index)) { previous.load(in); }
        Map<Path, Path> changes = new LinkedHashMap<>();
        try (var files = Files.list(stage)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!exportFile(name) || (install && !mapping(name) && !pack(name))) continue;
                if (pack(name)) {
                    try (var zip = new ZipFile(file.toFile())) {
                        if (zip.getEntry("manifest.json") == null) throw new IOException("Missing manifest in " + name);
                    }
                }
                String sha = digest(file);
                next.setProperty(name, sha);
                Path dest = target(root, name, install);
                if (sha.equals(previous.getProperty(name)) && Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)
                        && sha.equals(digest(dest))) continue;
                changes.put(dest, file);
            }
        }
        if (next.stringPropertyNames().stream().noneMatch(ManagedBedrockFiles::pack))
            throw new IOException("No Bedrock packs generated");
        for (String name : previous.stringPropertyNames()) {
            if (!next.containsKey(name)) changes.put(target(root, name, install), null);
        }
        if (install) {
            // Exports from older versions left packs and mappings with CustomiZer's names but no
            // index; Geyser would keep serving packs for namespaces that no longer exist.
            for (String dir : List.of("packs", "custom_mappings")) {
                Path folder = root.resolve(dir);
                if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var listed = Files.list(folder)) {
                    for (Path old : listed.toList()) {
                        String name = old.getFileName().toString();
                        boolean ours = dir.equals("packs") ? pack(name) : mapping(name);
                        if (ours && !next.containsKey(name)) changes.putIfAbsent(old, null);
                    }
                }
            }
        }
        List<Path> foreign = new ArrayList<>();
        for (Path dest : changes.keySet()) {
            if (!Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) continue;
            String name = dest.getFileName().toString();
            if (!Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Keeping existing non-file " + dest + ". Move it aside or disable resourcepack.geyser.auto-install.");
            if (install && !digest(dest).equals(previous.getProperty(name))) foreign.add(dest);
        }
        if (!current.getAsBoolean()) return false;
        if (!foreign.isEmpty()) {
            Path kept = root.resolve(REPLACED);
            if (Files.isSymbolicLink(kept)) throw new IOException("Refusing linked directory " + kept);
            Files.createDirectories(kept);
            for (Path dest : foreign) {
                Path copy = kept.resolve(dest.getFileName());
                Files.copy(dest, copy, StandardCopyOption.REPLACE_EXISTING);
                notice.accept((changes.get(dest) == null ? "Retired " : "Replaced ") + dest
                        + ", which this export did not write; the old file is kept in " + copy);
            }
        }
        if (changes.isEmpty() && Files.exists(index)) return true;
        Path work = Files.createTempDirectory(root, ".cz-update-");
        Map<Path, Path> backups = new LinkedHashMap<>();
        boolean keepBackup = false;
        try {
            Path manifest = work.resolve("next");
            try (var out = Files.newOutputStream(manifest)) { next.store(out, "CustomiZer generated files"); }
            changes.put(index, manifest);
            for (var entry : changes.entrySet()) {
                Path dest = entry.getKey(), source = entry.getValue();
                Path incoming = work.resolve("incoming");
                if (source != null) Files.copy(source, incoming, StandardCopyOption.COPY_ATTRIBUTES);
                Path backup = null;
                if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
                    backup = work.resolve("old-" + backups.size());
                    Files.move(dest, backup);
                }
                backups.put(dest, backup);
                if (source != null) Files.move(incoming, dest);
            }
            if (current.getAsBoolean()) return true;
            throw new IOException("Build superseded during publication");
        } catch (IOException | RuntimeException failure) {
            for (var entry : backups.entrySet()) {
                try {
                    if (entry.getValue() == null) Files.deleteIfExists(entry.getKey());
                    else Files.move(entry.getValue(), entry.getKey(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException rollback) {
                    keepBackup = true;
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        } finally {
            if (!keepBackup) {
                try (var files = Files.list(work)) {
                    for (Path file : files.toList()) Files.deleteIfExists(file);
                }
                Files.delete(work);
            }
        }
    }

    public static String digest(Path file) throws IOException {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file), hash)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
