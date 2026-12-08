package fr.elias.customizer.geyser;

import fr.elias.customiZer.api.bedrock.EntityBridge;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.*;

/** Startup registration follows the installed pack, independent of Paper plugin enable order. */
record InstalledCatalog(UUID pack, Map<String, Type> types) {
    record Type(
            String id, String base, String model, String revision, Map<String, Integer> states) {
        boolean matches(String[] snapshot, String javaType) {
            return snapshot.length == 5
                    && id.equals(snapshot[0])
                    && model.equals(snapshot[1])
                    && base.equals(javaType)
                    && revision.equals(snapshot[4]);
        }

        int selection(String[] snapshot) {
            Integer slot = states.get(snapshot[2]);
            return slot == null ? 0 : slot * 2 + ("1".equals(snapshot[3]) ? 1 : 0);
        }
    }

    static InstalledCatalog read(Path path) throws IOException {
        try (ZipFile zip = new ZipFile(path.toFile())) {
            var entry = zip.getEntry(EntityBridge.INDEX);
            if (entry == null || entry.getSize() > 4_194_304)
                throw new IOException("Missing or oversized entity index");
            Properties p = new Properties();
            try (var reader =
                    new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                p.load(reader);
            }
            if (!"1".equals(p.getProperty("format")))
                throw new IOException("Unsupported entity pack index version");
            Map<String, Type> types = new TreeMap<>();
            for (String key : p.stringPropertyNames()) {
                if (!key.startsWith("id.") || !key.endsWith(".base")) continue;
                String id = key.substring(3, key.length() - 5);
                if (!id.matches("[a-z0-9_-]+")) throw new IOException("Invalid entity ID " + id);
                String prefix = "id." + id + ".";
                String model = p.getProperty(prefix + "model", "");
                String base = p.getProperty(key);
                if (!model.matches("[a-z0-9_-]+") || !base.matches("minecraft:[a-z0-9_]+"))
                    throw new IOException("Invalid definition " + id);
                for (String file :
                        List.of(
                                "entity/" + id + ".entity.json",
                                "models/entity/" + id + ".geo.json",
                                "textures/entity/" + id + ".png",
                                "animations/" + id + ".animation.json",
                                "animation_controllers/" + id + ".controller.json",
                                "manifest.json"))
                    if (zip.getEntry(file) == null) throw new IOException("Missing " + file);
                Map<String, Integer> states = new HashMap<>();
                int count = Integer.parseInt(p.getProperty(prefix + "count"));
                if (count < 0 || count > 4095)
                    throw new IOException("Invalid animation count for " + id);
                for (int i = 1; i <= count; i++) {
                    String name = p.getProperty(prefix + "state." + i);
                    if (name == null || name.isBlank() || states.put(name, i) != null)
                        throw new IOException("Invalid animation index " + id);
                }
                String revision = p.getProperty(prefix + "revision", "");
                if (!revision.matches("[a-f0-9]{64}"))
                    throw new IOException("Invalid model revision for " + id);
                types.put(id, new Type(id, base, model, revision, Map.copyOf(states)));
            }
            return new InstalledCatalog(
                    UUID.fromString(p.getProperty("pack.uuid")), Map.copyOf(types));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IOException("Invalid entity pack index: " + e.getMessage(), e);
        }
    }
}
