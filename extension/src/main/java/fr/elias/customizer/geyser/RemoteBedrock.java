package fr.elias.customizer.geyser;

import fr.elias.customiZer.api.bedrock.ManagedBedrockFiles;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

/** Pull only verified publisher-owned assets from one administrator-configured HTTPS origin. */
final class RemoteBedrock {
    interface Source { InputStream open(String name) throws IOException; }
    private final Source source;
    private final Path root;
    private Properties last;
    private long nextPoll;

    RemoteBedrock(Path root, Source source) {
        this.root = root;
        this.source = source;
    }

    static RemoteBedrock connect(Path root, String url) {
        URI base = URI.create(url.endsWith("/") ? url : url + "/");
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null
                || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null)
            throw new IllegalArgumentException("Expected an HTTPS directory URL");
        return new RemoteBedrock(root, name -> {
            var connection = (HttpsURLConnection) base.resolve(name).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setUseCaches(false);
            String token = System.getenv("CUSTOMIZER_SYNC_TOKEN");
            if (token != null && !token.isBlank()) connection.setRequestProperty("Authorization", "Bearer " + token);
            int status = connection.getResponseCode();
            if (status != 200) {
                connection.disconnect();
                throw new IOException("HTTP " + status + " for " + name);
            }
            return connection.getInputStream();
        });
    }

    boolean poll() throws IOException {
        if (System.currentTimeMillis() < nextPoll) return false;
        nextPoll = System.currentTimeMillis() + 30000;
        return sync();
    }

    private Properties readIndex() throws IOException {
        Properties p = new Properties();
        try (var in = source.open(ManagedBedrockFiles.INDEX)) {
            byte[] data = in.readNBytes(524289);
            if (data.length > 524288) throw new IOException("Remote index too large");
            p.load(new ByteArrayInputStream(data));
        }
        p.keySet().removeIf(k -> !ManagedBedrockFiles.pack((String)k) && !ManagedBedrockFiles.mapping((String)k));
        if (p.size() > 2048 || p.stringPropertyNames().stream().noneMatch(ManagedBedrockFiles::pack))
            throw new IOException("Invalid remote pack count");
        for (String name : p.stringPropertyNames())
            if (!p.getProperty(name).matches("[a-f0-9]{64}")) throw new IOException("Invalid checksum for " + name);
        return p;
    }

    boolean sync() throws IOException {
        Properties index = readIndex();
        if (index.equals(last)) return false;
        Path stage = Files.createTempDirectory(root, ".cz-remote-");
        try {
            long remaining = 1024L * 1024 * 1024;
            byte[] buffer = new byte[65536];
            for (String name : new TreeSet<>(index.stringPropertyNames())) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                Path target = stage.resolve(name);
                String hash = index.getProperty(name);
                Path installed = root.resolve(ManagedBedrockFiles.pack(name) ? "packs" : "custom_mappings").resolve(name);
                if (Files.isRegularFile(installed, LinkOption.NOFOLLOW_LINKS)
                        && hash.equals(ManagedBedrockFiles.digest(installed))) Files.copy(installed, target);
                else try (var in = source.open(name); var out = Files.newOutputStream(target)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        remaining -= n;
                        if (remaining < 0 || Thread.currentThread().isInterrupted())
                            throw new IOException("Download interrupted or exceeded 1 GiB");
                        out.write(buffer,0,n);
                    }
                }
                if (!hash.equals(ManagedBedrockFiles.digest(target))) throw new IOException("Checksum mismatch for " + name);
            }
            if (!index.equals(readIndex())) throw new IOException("Remote publication changed during transfer");
            if (!ManagedBedrockFiles.publish(stage, root, true, () -> !Thread.currentThread().isInterrupted())) return false;
            last = index;
            return true;
        } finally {
            try (var paths = Files.list(stage)) {
                for (Path file : paths.toList()) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(stage);
        }
    }
}
