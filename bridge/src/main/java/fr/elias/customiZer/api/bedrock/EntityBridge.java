package fr.elias.customiZer.api.bedrock;

import java.lang.management.ManagementFactory;

import javax.management.*;

/** Same-JVM protocol. Only bootstrap-classloader types cross the Paper/extension boundary. */
public final class EntityBridge {
    private EntityBridge() {}

    public static final String PACK = "customizer_entities.mcpack";
    public static final String INDEX = "customizer/entities.properties";
    public static final ObjectName PAPER = name("Paper");
    public static final ObjectName GEYSER = name("Geyser");

    private static ObjectName name(String side) {
        try {
            return new ObjectName("fr.elias.customizer:type=EntityBridgeV1,side=" + side);
        } catch (MalformedObjectNameException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public interface Paper {
        /**
         * For a managed UUID returns definition ID, model ID, animation alias, replay parity and
         * layout revision.
         */
        String[] lookup(String uuid);
    }

    public interface Geyser {
        default String textProfile(String uuid) { return ""; }

        String getVersion();

        String[] getRegistered();

        void changed(String uuid, int javaId, String[] trackingPlayers);
    }

    public static MBeanServer server() {
        return ManagementFactory.getPlatformMBeanServer();
    }

    public static <T> T proxy(ObjectName name, Class<T> contract) {
        return JMX.newMBeanProxy(server(), name, contract);
    }

    public static <T> void register(ObjectName name, Class<T> contract, T instance)
            throws JMException {
        server().registerMBean(new StandardMBean(instance, contract), name);
    }
}
