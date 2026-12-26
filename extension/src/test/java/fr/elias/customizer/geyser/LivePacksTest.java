package fr.elias.customizer.geyser;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.*;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineResourcePacksEvent;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;
import org.geysermc.geyser.api.pack.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

public class LivePacksTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void startupPacksAreSwappedForSnapshotsWithTheirOptions() throws Exception {
        Path root = temp.getRoot().toPath();
        Path packs = Files.createDirectory(root.resolve("packs"));
        Path managed = packs.resolve("customizer_bedrock_shared.mcpack");
        Files.write(managed, new byte[] {1, 2, 3});
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(managed)));
        Files.writeString(root.resolve(".customizer-managed.properties"), managed.getFileName() + "=" + digest);
        Path cache = root.resolve("cache");
        var managedPack = mock(ResourcePack.class);
        var managedCodec = mock(PathPackCodec.class);
        when(managedPack.codec()).thenReturn(managedCodec);
        when(managedCodec.path()).thenReturn(managed);
        UUID managedId = UUID.randomUUID();
        when(managedPack.uuid()).thenReturn(managedId);
        var userPack = mock(ResourcePack.class);
        var userCodec = mock(PathPackCodec.class);
        when(userPack.codec()).thenReturn(userCodec);
        when(userCodec.path()).thenReturn(packs.resolve("user.mcpack"));
        ResourcePackOption<?> option = mock(ResourcePackOption.class);
        var event = mock(GeyserDefineResourcePacksEvent.class);
        when(event.resourcePacks()).thenReturn(List.of(managedPack, userPack));
        when(event.options(managedId)).thenReturn(List.of(option));
        var copyCodec = mock(PackCodec.class);
        var copy = mock(ResourcePack.class);
        try (var factories = mockStatic(ResourcePack.class); var codecs = mockStatic(PackCodec.class)) {
            codecs.when(() -> PackCodec.path(cache.resolve(digest + ".mcpack"))).thenReturn(copyCodec);
            factories.when(() -> ResourcePack.create(copyCodec)).thenReturn(copy);
            LivePacks.isolate(event, packs, cache);
        }
        verify(event).unregister(managedId);
        verify(event).register(copy, option);
        verify(event, never()).unregister(userPack.uuid());
        assertTrue(Files.isRegularFile(cache.resolve(digest + ".mcpack")));
    }

    @Test public void onlyCommittedPacksReachSessions() throws Exception {
        Path root = temp.getRoot().toPath();
        Path packs = Files.createDirectory(root.resolve("packs"));
        Path file = packs.resolve("customizer_bedrock_shared.mcpack");
        String profile = "style.example:rare=60672";
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("customizer/text.properties"));
            zip.write(profile.getBytes());
        }
        byte[] original = Files.readAllBytes(file);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
        Path index = root.resolve(".customizer-managed.properties");
        Files.writeString(index, file.getFileName() + "=" + digest);
        Path cache = root.resolve("cache");
        var paths = new ArrayList<>(List.of(file, packs.resolve("user.mcpack"), packs.resolve("customizer_entities.mcpack")));
        LivePacks.isolate(paths, packs, cache);
        assertEquals(cache.resolve(digest + ".mcpack"), paths.get(0));
        assertEquals(packs.resolve("user.mcpack"), paths.get(1));
        assertEquals(packs.resolve("customizer_entities.mcpack"), paths.get(2));
        assertArrayEquals(original, Files.readAllBytes(paths.get(0)));
        var replacement = mock(ResourcePack.class);
        when(replacement.uuid()).thenReturn(UUID.randomUUID());
        var previous = mock(ResourcePack.class);
        var codec = mock(PathPackCodec.class);
        when(previous.codec()).thenReturn(codec);
        when(codec.path()).thenReturn(file);
        when(previous.uuid()).thenReturn(UUID.randomUUID());
        var unrelated = mock(ResourcePack.class);
        var event = mock(SessionLoadResourcePacksEvent.class);
        when(event.resourcePacks()).thenReturn(List.of(previous, unrelated));
        when(event.unregister(previous.uuid())).thenReturn(true);
        when(event.register(replacement)).thenReturn(true);
        try (var service = new LivePacks(packs, cache, s -> {});
             var factories = mockStatic(ResourcePack.class);
             var codecs = mockStatic(PackCodec.class)) {
            codecs.when(() -> PackCodec.path(cache.resolve(digest + ".mcpack"))).thenReturn(codec);
            factories.when(() -> ResourcePack.create(codec)).thenReturn(replacement);
            service.refresh();
            Files.writeString(file, "partial");
            Files.writeString(index, file.getFileName() + "=" + "0".repeat(64));
            assertThrows(IOException.class, service::refresh);
            assertArrayEquals(original, Files.readAllBytes(cache.resolve(digest + ".mcpack")));
            assertEquals(profile, service.offer(event));
            verify(event).unregister(previous.uuid());
            verify(event).register(replacement);
            verify(unrelated, never()).uuid();
            Files.setLastModifiedTime(paths.get(0), java.nio.file.attribute.FileTime.fromMillis(1000));
            Files.writeString(index, "");
            service.refresh();
            assertArrayEquals("Registry codec still reads this snapshot on join",
                    original, Files.readAllBytes(paths.get(0)));
        }
    }
}
