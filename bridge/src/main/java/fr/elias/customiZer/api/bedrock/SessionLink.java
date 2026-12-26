package fr.elias.customiZer.api.bedrock;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** One backend/proxy pair. Both endpoints use IPv4 loopback, with SSH forwarding across hosts.
 * No object deserialization. Neither game thread waits on network I/O. */
public final class SessionLink implements AutoCloseable, EntityBridge.Geyser {
    public record Instance(int javaId, String[] state) {}
    private final Map<String,Instance> local = new ConcurrentHashMap<>();
    private final Map<String,String> profiles = new ConcurrentHashMap<>();
    private final Consumer<String> log;
    private final String secret;
    private volatile String[] catalog = {};
    private volatile Set<String> members = Set.of();
    private final boolean routed;

    public void members(Set<String> players) {
        if (!routed || listener != null) throw new IllegalStateException("Backend routes only");
        members = Set.copyOf(players);
    }

    public boolean serves(String viewer) {
        return !routed || members.contains(viewer);
    }
    private volatile Socket active;
    private volatile boolean closed;
    private ServerSocket listener;
    private Thread worker;
    private volatile long lastRead;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r,"cz-session-watchdog"); t.setDaemon(true); return t;
    });

    public SessionLink(String secret, Consumer<String> log) {
        this(secret, log, false);
    }

    public SessionLink(String secret, Consumer<String> log, boolean routed) {
        this.routed = routed;
        if (secret == null || secret.length()<32) throw new IllegalArgumentException("Set CUSTOMIZER_SESSION_KEY (32+ characters)");
        this.secret=secret;
        this.log=log;
    }

    public int listen(int port, EntityBridge.Geyser proxy, Supplier<Map<String,String>> clients) throws IOException {
        listener = new ServerSocket(port,1,InetAddress.getByName("127.0.0.1"));
        run(() -> listener.accept(),proxy,clients);
        return listener.getLocalPort();
    }

    public void connect(int port) {
        run(() -> new Socket("127.0.0.1",port),null,null);
    }

    private void run(Callable<Socket> open, EntityBridge.Geyser proxy, Supplier<Map<String,String>> clients) {
        timer.scheduleWithFixedDelay(() -> {
            Socket s = active;
            if (s != null && System.nanoTime()-lastRead > 8_000_000_000L) try { s.close(); } catch(IOException ignored) {}
        },2,2,TimeUnit.SECONDS);
        worker = new Thread(() -> {
            String previous = "";
            while (!closed) {
                try (Socket s = open.call()) {
                    if (closed) break;
                    lastRead = System.nanoTime();
                    active = s;
                    s.setSoTimeout(5000);
                    s.setTcpNoDelay(true);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    verify(in,out,proxy != null);
                    log.accept("CustomiZer session link connected");
                    previous = "";
                    if (proxy == null) backend(in,out);
                    else relay(in,out,proxy,clients);
                } catch (Exception ex) {
                    if (!closed && !previous.equals(ex.toString())) log.accept("Session link disconnected: "+ex);
                    previous=ex.toString();
                } finally {
                    active=null;
                    profiles.clear();
                    catalog=new String[0];
                    if (proxy != null) {
                        members = Set.of();
                        local.clear();
                    }
                }
                try { Thread.sleep(1000); } catch (InterruptedException stopped) { break; }
            }
        },"cz-session-link");
        worker.setDaemon(true);
        worker.start();
    }

    private void verify(DataInputStream in, DataOutputStream out, boolean server) throws Exception {
        byte[] mine = new byte[32], other = new byte[32], proof = new byte[32];
        new SecureRandom().nextBytes(mine);
        out.write(mine); out.flush(); in.readFully(other);
        var mac = Mac.getInstance("HmacSHA256");
        String key = routed ? "cz-routes-v1:" + secret : secret;
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        mac.update((byte)(server ? 1 : 0)); mac.update(mine);
        out.write(mac.doFinal(other)); out.flush(); in.readFully(proof);
        mac.update((byte)(server ? 0 : 1)); mac.update(other);
        if (!MessageDigest.isEqual(proof,mac.doFinal(mine))) throw new IOException("Session authentication failed");
    }

    private static int count(DataInputStream in,int max) throws IOException {
        int n=in.readInt();
        if (n<0 || n>max) throw new IOException("Invalid session frame size");
        return n;
    }

    private void backend(DataInputStream in,DataOutputStream out) throws Exception {
        var ids = new String[count(in,65536)];
        for(int i=0;i<ids.length;i++) ids[i]=in.readUTF();
        catalog=ids;
        var sent = new HashMap<String,Instance>();
        Set<String> previous = null;
        while(!closed) {
            if (routed) {
                var snapshot = members;
                boolean changed = !snapshot.equals(previous);
                out.writeBoolean(changed);
                if (changed) {
                    out.writeInt(snapshot.size());
                    for (String id : snapshot) out.writeUTF(id);
                    previous = snapshot;
                }
            }
            for (var entry : local.entrySet()) {
                var value=entry.getValue();
                if (sent.put(entry.getKey(),value)==value) continue;
                out.writeUTF(entry.getKey()); out.writeInt(value.javaId);
                for(String part:value.state) out.writeUTF(part);
            }
            for (var it=sent.keySet().iterator();it.hasNext();) {
                var id=it.next();
                if (!local.containsKey(id)) { out.writeUTF(id); out.writeInt(-1); it.remove(); }
            }
            out.writeUTF(""); out.flush();
            for(int i=count(in,8192);i>0;i--) {
                String uuid=UUID.fromString(in.readUTF()).toString();
                int length=count(in,524288);
                if (length==0) profiles.remove(uuid);
                else {
                    byte[] data=new byte[length]; in.readFully(data);
                    profiles.put(uuid,new String(data,StandardCharsets.UTF_8));
                }
            }
            lastRead=System.nanoTime();
            Thread.sleep(25);
        }
    }

    private void relay(DataInputStream in,DataOutputStream out,EntityBridge.Geyser proxy,
                       Supplier<Map<String,String>> clients) throws Exception {
        String[] ids=proxy.getRegistered();
        out.writeInt(ids.length);
        for(String id:ids) out.writeUTF(id);
        out.flush();
        var sent=new HashMap<String,String>();
        while(!closed) {
            if (routed && in.readBoolean()) {
                var routes = new HashSet<String>();
                for (int n = count(in, 8192); n > 0; n--)
                    routes.add(UUID.fromString(in.readUTF()).toString());
                members = Set.copyOf(routes);
            }
            var current = new HashMap<>(clients.get());
            if (routed) current.keySet().retainAll(members);
            String[] viewers=current.keySet().toArray(String[]::new);
            for(String key; !(key=in.readUTF()).isEmpty();) {
                String id=UUID.fromString(key).toString();
                int javaId=in.readInt();
                if(javaId<0) { local.remove(id); continue; }
                String[] state=new String[5];
                for(int i=0;i<5;i++) state[i]=in.readUTF();
                local.put(id,new Instance(javaId,state));
                proxy.changed(id,javaId,viewers);
            }
            lastRead=System.nanoTime();
            var changed=new HashSet<>(sent.keySet());
            changed.addAll(current.keySet());
            changed.removeIf(id -> Objects.equals(sent.get(id),current.get(id)));
            out.writeInt(changed.size());
            for(String id:changed) {
                byte[] data=current.getOrDefault(id,"").getBytes(StandardCharsets.UTF_8);
                out.writeUTF(id); out.writeInt(data.length); out.write(data);
            }
            out.flush(); sent.clear(); sent.putAll(current);
        }
    }

    public void put(String uuid,int javaId,String[] state) {
        if (state.length!=5 || javaId<0) throw new IllegalArgumentException();
        local.put(uuid,new Instance(javaId,state.clone()));
    }
    public void remove(String uuid) { local.remove(uuid); }
    public String[] lookup(String uuid) {
        var value=local.get(uuid);
        return value==null ? new String[0] : value.state.clone();
    }
    public String textProfile(String uuid) { return profiles.getOrDefault(uuid,""); }
    public String[] getRegistered() { return catalog.clone(); }
    public String getVersion() { return "Remote Geyser session link"; }
    public void changed(String uuid,int javaId,String[] viewers) {}
    public void close() {
        closed=true;
        timer.shutdownNow();
        if (worker!=null) worker.interrupt();
        try { if(listener!=null) listener.close(); } catch(IOException ignored) {}
        try { Socket s=active; if(s!=null) s.close(); } catch(IOException ignored) {}
    }
}
