package fr.elias.customizer.geyser;

import fr.elias.customiZer.api.bedrock.EntityBridge;

import org.geysermc.event.subscribe.Subscribe;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.entity.custom.CustomEntityDefinition;
import org.geysermc.geyser.api.entity.property.type.GeyserIntEntityProperty;
import org.geysermc.geyser.api.entity.type.GeyserEntity;
import org.geysermc.geyser.api.event.bedrock.*;
import org.geysermc.geyser.api.event.java.ServerSpawnEntityEvent;
import org.geysermc.geyser.api.event.lifecycle.*;
import org.geysermc.geyser.api.extension.Extension;
import org.geysermc.geyser.api.util.Identifier;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import javax.management.JMException;

public final class EntityExtension implements Extension, EntityBridge.Geyser {
    private record Registered(InstalledCatalog.Type type, CustomEntityDefinition definition) {}

    private final Map<String, Registered> types = new ConcurrentHashMap<>();
    private final Map<String, GeyserIntEntityProperty> selectors = new ConcurrentHashMap<>();
    private final Set<GeyserConnection> offered = ConcurrentHashMap.newKeySet();
    private final Map<String, GeyserConnection> viewers = new ConcurrentHashMap<>();
    private final EntityBridge.Paper paper =
            EntityBridge.proxy(EntityBridge.PAPER, EntityBridge.Paper.class);
    private volatile UUID pack;
    private volatile Set<String> baseTypes = Set.of();
    private volatile boolean running;
    private boolean ownsEndpoint;
    private boolean enabled = true;
    private String remoteUrl = "";
    private volatile LivePacks live;
    private final java.util.List<fr.elias.customiZer.api.bedrock.SessionLink> sessions =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private Map<String,String> sessionProfiles() {
        var result = new HashMap<String,String>();
        profiles.forEach((connection,profile) -> {
            var id = connection.javaUuid();
            if (id != null) result.put(id.toString(),profile);
        });
        return result;
    }
    private final Map<GeyserConnection, String> profiles = new ConcurrentHashMap<>();

    @Override public String textProfile(String uuid) {
        for (var entry : profiles.entrySet())
            if (uuid.equals(String.valueOf(entry.getKey().javaUuid()))) return entry.getValue();
        return "";
    }

    @Subscribe
    public void configure(GeyserPreInitializeEvent event) {
        try {
            Files.createDirectories(dataFolder());
            Path config = dataFolder().resolve("config.properties");
            if (Files.notExists(config))
                Files.writeString(config, "enabled=true\nremote-url=\n", StandardOpenOption.CREATE_NEW);
            Properties values = new Properties();
            try (var reader = Files.newBufferedReader(config)) {
                values.load(reader);
            }
            enabled = Boolean.parseBoolean(values.getProperty("enabled", "true"));
            remoteUrl = values.getProperty("remote-url", "").trim();
        } catch (Exception e) {
            enabled = false;
            logger().error("Cannot load extension configuration", e);
        }
    }

    @Subscribe
    public void isolatePacks(GeyserDefineResourcePacksEvent event) {
        // GeyserLoadResourcePacksEvent is gone in Geyser 2.13; listening to it stopped Geyser from loading at all.
        if (!enabled) return;
        try {
            LivePacks.isolate(event, geyserApi().packDirectory(), dataFolder().resolve("live-cache"));
        } catch (Exception failure) {
            logger().warning("Could not isolate startup packs for live updates: " + failure);
        }
    }

    @Subscribe
    public void define(GeyserDefineEntitiesEvent event) {
        types.clear();
        selectors.clear();
        pack = null;
        offered.clear();
        viewers.clear();
        baseTypes = Set.of();
        if (!enabled) return;
        Path path = geyserApi().packDirectory().resolve(EntityBridge.PACK);
        if (!Files.isRegularFile(path)) {
            logger().warning(
                            "Missing "
                                    + path
                                    + "; export and install the entity pack, then restart.");
            return;
        }
        try {
            var catalog = InstalledCatalog.read(path);
            for (var type : catalog.types().values()) {
                var definition = CustomEntityDefinition.of("customizer:" + type.id());
                try {
                    event.register(definition);
                    types.put(type.id(), new Registered(type, definition));
                } catch (IllegalArgumentException | IllegalStateException conflict) {
                    logger().warning(
                                    "Registration conflict for "
                                            + type.id()
                                            + ": "
                                            + conflict.getMessage());
                }
            }
            Set<String> bases = new HashSet<>();
            for (var registered : types.values()) bases.add(registered.type.base());
            baseTypes = Set.copyOf(bases);
            pack = catalog.pack();
            logger().info(
                            "Registered "
                                    + types.size()
                                    + " CustomiZer entity types from "
                                    + path.getFileName());
        } catch (Exception e) {
            logger().error("Entity pack registration failed", e);
        }
    }

    @Subscribe
    public void properties(GeyserDefineEntityPropertiesEvent event) {
        for (var entry : types.values()) {
            var property =
                    event.registerIntegerProperty(
                            entry.definition.identifier(),
                            Identifier.of("customizer:playback"),
                            0,
                            Math.max(1, entry.type.states().size() * 2 + 1),
                            0);
            selectors.put(entry.type.id(), property);
        }
    }

    @Subscribe
    public void ready(GeyserPostInitializeEvent event) {
        if (!enabled) return;
        try {
            EntityBridge.register(EntityBridge.GEYSER, EntityBridge.Geyser.class, this);
            ownsEndpoint = true;
            running = true;
            if (event != null) {
                live = new LivePacks(geyserApi().packDirectory(), dataFolder().resolve("live-cache"),
                        message -> logger().info(message));
                RemoteBedrock remote = null;
                if (!remoteUrl.isEmpty()) try {
                    remote = RemoteBedrock.connect(geyserApi().packDirectory().toAbsolutePath().getParent(), remoteUrl);
                } catch (IllegalArgumentException invalid) {
                    logger().warning("Invalid remote-url. Remote synchronization disabled.");
                }
                live.start(remote);
                String port = System.getenv("CUSTOMIZER_SESSION_PORT");
                if (port != null && !port.isBlank() && !EntityBridge.server().isRegistered(EntityBridge.PAPER)) {
                    boolean routed = port.contains(",") || Boolean.parseBoolean(System.getenv("CUSTOMIZER_SESSION_ROUTED"));
                    for (String endpoint : port.split(",")) try {
                        var link = new fr.elias.customiZer.api.bedrock.SessionLink(System.getenv("CUSTOMIZER_SESSION_KEY"),
                                msg -> logger().info(msg), routed);
                        int number = Integer.parseInt(endpoint.strip());
                        if (number < 1 || number > 65535) throw new IllegalArgumentException("Invalid route port");
                        sessions.add(link);
                        try { link.listen(number,this,this::sessionProfiles); }
                        catch (Exception failure) { sessions.remove(link); link.close(); throw failure; }
                    } catch (Exception failure) { logger().warning("Session link unavailable: " + failure.getMessage()); }
                }
            }
        } catch (JMException e) {
            logger().error("Cannot register local entity bridge", e);
        }
    }

    @Subscribe(postOrder = org.geysermc.event.PostOrder.LAST)
    public void offered(SessionLoadResourcePacksEvent event) {
        var assets = live;
        if (assets != null) profiles.put(event.connection(), assets.offer(event));
        if (pack != null && event.resourcePacks().stream().anyMatch(p -> p.uuid().equals(pack)))
            offered.add(event.connection());
    }

    @Subscribe
    public void disconnect(SessionDisconnectEvent event) {
        var connection = event.connection();
        offered.remove(connection);
        profiles.remove(connection);
        if (connection.javaUuid() != null)
            viewers.remove(connection.javaUuid().toString(), connection);
    }

    private String[] lookup(String uuid, GeyserConnection connection) {
        try {
            if (EntityBridge.server().isRegistered(EntityBridge.PAPER)) return paper.lookup(uuid);
            var viewer = String.valueOf(connection.javaUuid());
            fr.elias.customiZer.api.bedrock.SessionLink selected = null;
            for (var route : sessions) if (route.serves(viewer)) {
                if (selected != null) return new String[0];
                selected = route;
            }
            if (selected != null) return selected.lookup(uuid);
        } catch (RuntimeException unavailable) {
            logger().debug("Paper entity bridge unavailable: " + unavailable.getMessage());
        }
        return new String[0];
    }

    @Subscribe
    public void spawn(ServerSpawnEntityEvent event) {
        if (!running || !offered.contains(event.connection()) || event.uuid() == null) return;
        var identifier = event.entityType().identifier();
        String base = identifier.namespace() + ":" + identifier.path();
        if (!baseTypes.contains(base)) return;
        String uuid = event.uuid().toString();
        String[] state = lookup(uuid,event.connection());
        if (state.length == 0) return;
        Registered target = types.get(state[0]);
        if (target == null
                || !target.type.matches(state, base)
                || !selectors.containsKey(target.type.id())) return;
        var viewer = event.connection().javaUuid();
        if (viewer == null) return;
        viewers.put(viewer.toString(), event.connection());
        event.definition(target.definition);
        event.preSpawnConsumer(
                entity -> {
                    String[] latest = lookup(uuid,event.connection());
                    if (target.type.matches(latest, target.type.base()))
                        apply(target, entity, latest);
                });
    }

    private void apply(Registered type, GeyserEntity entity, String[] state) {
        var selector = selectors.get(type.type.id());
        if (selector != null) entity.updateProperty(selector, type.type.selection(state));
    }

    /**
     * The future-based public lookup schedules the cache read on the connection event loop. UUID
     * and definition checks also protect reused numeric IDs across unloads/world changes.
     */
    @SuppressWarnings("removal")
    public void changed(String uuid, int javaId, String[] trackingPlayers) {
        if (!running || offered.isEmpty()) return;
        UUID expected = UUID.fromString(uuid);
        for (String player : trackingPlayers) {
            GeyserConnection connection = viewers.get(player);
            if (connection == null) continue;
            connection
                    .entities()
                    .entityByJavaId(javaId)
                    .thenAccept(
                            entity -> {
                                if (!running
                                        || !offered.contains(connection)
                                        || entity == null
                                        || !expected.equals(entity.uuid())) return;
                                String[] latest = lookup(uuid,connection);
                                if (latest.length != 5) return;
                                Registered type = types.get(latest[0]);
                                if (type != null
                                        && type.type.matches(latest, type.type.base())
                                        && type.definition.equals(entity.definition()))
                                    apply(type, entity, latest);
                            })
                    .exceptionally(
                            error -> {
                                logger().debug("Animation update: " + error.getMessage());
                                return null;
                            });
        }
    }

    public String[] getRegistered() {
        return types.values().stream()
                .map(r -> r.type.id() + "=" + r.type.revision())
                .sorted()
                .toArray(String[]::new);
    }

    public String getVersion() {
        return "CustomiZer-Geyser 1.0.0 / API 2.12.1 / pack " + pack;
    }

    @Subscribe
    public void shutdown(GeyserShutdownEvent event) {
        running = false;
        if (live != null) live.close();
        sessions.forEach(fr.elias.customiZer.api.bedrock.SessionLink::close);
        sessions.clear();
        live = null;
        profiles.clear();
        offered.clear();
        viewers.clear();
        selectors.clear();
        types.clear();
        pack = null;
        baseTypes = Set.of();
        if (ownsEndpoint)
            try {
                EntityBridge.server().unregisterMBean(EntityBridge.GEYSER);
            } catch (JMException e) {
                logger().warning(e.getMessage());
            }
        ownsEndpoint = false;
    }
}
