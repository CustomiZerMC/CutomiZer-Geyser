package fr.elias.customizer.geyser;

import fr.elias.customiZer.api.bedrock.ManagedBedrockFiles;
import java.io.*;
import java.nio.file.*;
import java.util.zip.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class BedrockRemoteTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void syncChecksHashesAndPreservesPreviousGeneration() throws Exception {
        Path stage = folder.newFolder().toPath(), server = folder.newFolder().toPath(), proxy = folder.newFolder().toPath();
        String name = "customizer_bedrock_shared.mcpack";
        String mapping = "customizer_items_test.json";
        try (var zip = new ZipOutputStream(Files.newOutputStream(stage.resolve(name)))) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write("{}".getBytes());
        }
        Files.writeString(stage.resolve(mapping), "{}");
        assertTrue(ManagedBedrockFiles.publish(stage, server, false, () -> true));
        var sync = new RemoteBedrock(proxy, file -> Files.newInputStream(server.resolve(file)));
        assertTrue(sync.sync());
        assertFalse(sync.sync());
        assertEquals(-1L, Files.mismatch(stage.resolve(name), proxy.resolve("packs").resolve(name)));
        Files.writeString(stage.resolve(mapping), "{\"changed\":true}");
        assertTrue(ManagedBedrockFiles.publish(stage, server, false, () -> true));
        Files.writeString(server.resolve(mapping), "incomplete");
        try { sync.sync(); fail(); } catch (IOException expected) { assertTrue(expected.getMessage().contains("Checksum")); }
        assertEquals("{}", Files.readString(proxy.resolve("custom_mappings").resolve(mapping)));
        try { RemoteBedrock.connect(proxy, "http://example.org"); fail(); }
        catch (IllegalArgumentException expected) { }
    }
}
