package fr.elias.customizer.geyser;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import fr.elias.customiZer.api.bedrock.EntityBridge;

import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.entity.EntityData;
import org.geysermc.geyser.api.entity.custom.CustomEntityDefinition;
import org.geysermc.geyser.api.entity.definition.JavaEntityType;
import org.geysermc.geyser.api.entity.property.type.GeyserIntEntityProperty;
import org.geysermc.geyser.api.entity.type.GeyserEntity;
import org.geysermc.geyser.api.event.bedrock.*;
import org.geysermc.geyser.api.event.java.ServerSpawnEntityEvent;
import org.geysermc.geyser.api.event.lifecycle.*;
import org.geysermc.geyser.api.extension.ExtensionLogger;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.util.Identifier;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.zip.*;

public class EntityExtensionTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final UUID packId = UUID.randomUUID();
    private final String revision = "ab".repeat(32);
    private final Map<String, String[]> snapshots = new HashMap<>();
    private final EntityExtension extension = spy(new EntityExtension());
    private final Map<String, CustomEntityDefinition> types = new HashMap<>();
    private final GeyserIntEntityProperty selector = mock(GeyserIntEntityProperty.class);
    private final GeyserConnection player = mock(GeyserConnection.class);
    private final GeyserDefineEntitiesEvent registry = mock(GeyserDefineEntitiesEvent.class);
    private final GeyserApi api = mock(GeyserApi.class);
    private final Properties index = new Properties();
    private Path archive;

    @Before
    public void start() throws Exception {
        var dir = temp.getRoot().toPath();
        archive = dir.resolve(EntityBridge.PACK);
        doReturn(api).when(extension).geyserApi();
        doReturn(mock(ExtensionLogger.class)).when(extension).logger();
        when(api.packDirectory()).thenReturn(dir);
        index.setProperty("format", "1");
        index.setProperty("pack.uuid", packId.toString());
        for (String id : List.of("fire_dragon", "frost_dragon")) {
            var prefix = "id." + id + ".";
            index.setProperty(prefix + "base", "minecraft:zombie");
            index.setProperty(prefix + "model", id);
            index.setProperty(prefix + "revision", revision);
            index.setProperty(prefix + "count", "1");
            index.setProperty(prefix + "state.1", "attack");
            types.put(id, mock(CustomEntityDefinition.class));
        }
        pack(null);
    }

    private void pack(String omit) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry(EntityBridge.INDEX));
            index.store(zip, null);
            zip.closeEntry();
            for (String id : types.keySet())
                for (var path :
                        List.of(
                                "entity/" + id + ".entity.json",
                                "models/entity/" + id + ".geo.json",
                                "textures/entity/" + id + ".png",
                                "animations/" + id + ".animation.json",
                                "animation_controllers/" + id + ".controller.json")) {
                    if (path.equals(omit)) continue;
                    zip.putNextEntry(new ZipEntry(path));
                    zip.closeEntry();
                }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.closeEntry();
        }
    }

    private void register() throws Exception {
        try (var factory = mockStatic(CustomEntityDefinition.class);
                var identifiers = mockStatic(Identifier.class)) {
            for (var e : types.entrySet()) {
                var identifier = mock(Identifier.class);
                when(e.getValue().identifier()).thenReturn(identifier);
                factory.when(() -> CustomEntityDefinition.of("customizer:" + e.getKey()))
                        .thenReturn(e.getValue());
            }
            extension.define(registry);
            types.values().forEach(t -> verify(registry).register(t));
            var properties = mock(GeyserDefineEntityPropertiesEvent.class);
            var key = mock(Identifier.class);
            identifiers.when(() -> Identifier.of("customizer:playback")).thenReturn(key);
            when(properties.registerIntegerProperty(any(), eq(key), eq(0), eq(3), eq(0)))
                    .thenReturn(selector);
            extension.properties(properties);
        }
        extension.ready(null);
    }

    private void offer(UUID packUuid) {
        var event = mock(SessionLoadResourcePacksEvent.class);
        var resource = mock(ResourcePack.class);
        when(resource.uuid()).thenReturn(packUuid);
        when(event.resourcePacks()).thenReturn(List.of(resource));
        when(event.connection()).thenReturn(player);
        extension.offered(event);
    }

    private ServerSpawnEntityEvent event(UUID uuid) {
        var e = mock(ServerSpawnEntityEvent.class);
        var javaType = mock(JavaEntityType.class);
        var id = mock(Identifier.class);
        when(id.namespace()).thenReturn("minecraft");
        when(id.path()).thenReturn("zombie");
        when(javaType.identifier()).thenReturn(id);
        when(e.entityType()).thenReturn(javaType);
        when(e.connection()).thenReturn(player);
        when(e.uuid()).thenReturn(uuid);
        return e;
    }

    @After
    public void close() throws Exception {
        extension.shutdown(null);
        if (EntityBridge.server().isRegistered(EntityBridge.PAPER))
            EntityBridge.server().unregisterMBean(EntityBridge.PAPER);
    }

    @Test
    @SuppressWarnings({"unchecked", "removal"})
    public void mapsSpecificInstancesAndSynchronizesOnTrackingAndReplay() throws Exception {
        register();
        var viewerId = UUID.randomUUID();
        when(player.javaUuid()).thenReturn(viewerId);
        String[] tracking = {viewerId.toString()};
        offer(packId);
        UUID frost = UUID.randomUUID(), fire = UUID.randomUUID();
        var unavailable = event(frost);
        extension.spawn(unavailable);
        verify(unavailable, never()).definition(any());
        EntityBridge.register(
                EntityBridge.PAPER,
                EntityBridge.Paper.class,
                uuid -> snapshots.getOrDefault(uuid, new String[0]));
        for (var entry : Map.of(frost, "frost_dragon", fire, "fire_dragon").entrySet()) {
            String id = entry.getValue();
            snapshots.put(
                    entry.getKey().toString(), new String[] {id, id, "attack", "0", revision});
            var spawn = event(entry.getKey());
            extension.spawn(spawn);
            verify(spawn).definition(types.get(id));
            ArgumentCaptor<Consumer<GeyserEntity>> consumer =
                    ArgumentCaptor.forClass(Consumer.class);
            verify(spawn).preSpawnConsumer(consumer.capture());
            var visual = mock(GeyserEntity.class);
            consumer.getValue().accept(visual);
            verify(visual).updateProperty(selector, 2);
        }
        var vanilla = event(UUID.randomUUID());
        extension.spawn(vanilla);
        verify(vanilla, never()).definition(any());
        var cache = mock(EntityData.class);
        when(player.entities()).thenReturn(cache);
        var tracked = mock(GeyserEntity.class);
        when(tracked.uuid()).thenReturn(frost);
        when(tracked.definition()).thenReturn(types.get("frost_dragon"));
        when(cache.entityByJavaId(42)).thenReturn(CompletableFuture.completedFuture(tracked));
        snapshots.get(frost.toString())[3] = "1";
        extension.changed(frost.toString(), 42, new String[] {UUID.randomUUID().toString()});
        verifyNoInteractions(tracked);
        EntityBridge.proxy(EntityBridge.GEYSER, EntityBridge.Geyser.class)
                .changed(frost.toString(), 42, tracking);
        verify(tracked).updateProperty(selector, 3);
        extension.changed(fire.toString(), 42, tracking);
        verify(tracked, times(1)).updateProperty(eq(selector), anyInt());
        snapshots.get(frost.toString())[2] = "";
        extension.changed(frost.toString(), 42, tracking);
        verify(tracked).updateProperty(selector, 0);

        var quit = mock(SessionDisconnectEvent.class);
        when(quit.connection()).thenReturn(player);
        extension.disconnect(quit);
        offer(UUID.randomUUID());
        var noPack = event(frost);
        extension.spawn(noPack);
        verify(noPack, never()).definition(any());
        offer(packId);
        var rejoin = event(frost);
        extension.spawn(rejoin);
        verify(rejoin).definition(types.get("frost_dragon"));
        snapshots.get(frost.toString())[4] = "b".repeat(64);
        var stale = event(frost);
        extension.spawn(stale);
        verify(stale, never()).definition(any());
        extension.shutdown(null);
        assertFalse(EntityBridge.server().isRegistered(EntityBridge.GEYSER));
        assertEquals(0, extension.getRegistered().length);
    }

    @Test
    public void rejectsUnreadableOrMismatchedCatalog() throws Exception {
        pack("models/entity/frost_dragon.geo.json");
        assertThrows(IOException.class, () -> InstalledCatalog.read(archive));
        index.setProperty("format", "2");
        pack(null);
        assertThrows(IOException.class, () -> InstalledCatalog.read(archive));
        index.setProperty("format", "1");
        index.setProperty("id.fire_dragon.revision", "old");
        pack(null);
        assertThrows(IOException.class, () -> InstalledCatalog.read(archive));
        Files.writeString(archive, "incomplete zip");
        assertThrows(IOException.class, () -> InstalledCatalog.read(archive));
    }

    @Test
    public void unknownEntityAndModelRevisionsStayIsolated() throws Exception {
        var catalog = InstalledCatalog.read(archive);
        var type = catalog.types().get("fire_dragon");
        for (int i = 0; i < 1024; i++) {
            String name = i % 2 == 0 ? "fire_dragon" : "frost_dragon";
            String[] snapshot = {name, name, "attack", "1", revision};
            assertEquals(i % 2 == 0, type.matches(snapshot, "minecraft:zombie"));
            assertFalse(type.matches(snapshot, "minecraft:husk"));
        }
        assertFalse(type.matches(new String[0], "minecraft:zombie"));
    }
}
