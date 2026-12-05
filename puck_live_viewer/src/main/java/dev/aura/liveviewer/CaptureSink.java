package dev.aura.liveviewer;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.HashMap;
import java.util.Map;

interface CaptureSink extends AutoCloseable {
    void write(String name, byte[] body) throws IOException;

    default long free() {
        return -1;
    }

    @Override
    void close() throws IOException;

    final class Usb implements CaptureSink {
        private final DataOutputStream out;

        Usb(OutputStream out) {
            this.out = new DataOutputStream(new BufferedOutputStream(out, 65536));
        }

        public void write(String name, byte[] body) throws IOException {
            byte[] key = name.getBytes(StandardCharsets.US_ASCII);
            out.writeInt(key.length);
            out.write(key);
            out.writeInt(body.length);
            out.write(body);
            out.flush();
        }

        public void close() throws IOException {
            out.flush();
        }
    }

    final class Local implements CaptureSink {
        final File folder;
        private final Map<String, FileOutputStream> journals = new HashMap<>();

        Local(File folder) throws IOException {
            this.folder = folder;
            Files.createDirectories(folder.toPath().getParent());
            Files.createDirectory(folder.toPath());
            Files.createDirectory(folder.toPath().resolve("rgb"));
            Files.createDirectory(folder.toPath().resolve("depth"));
        }

        public void write(String name, byte[] body) throws IOException {
            File target = new File(folder, name);
            if (name.endsWith(".jsonl")) {
                var out = journals.get(name);
                if (out == null) {
                    out = new FileOutputStream(target, true);
                    journals.put(name, out);
                }
                out.write(body);
            } else {
                if (name.equals("metadata.json"))
                    for (var out : journals.values()) out.getFD().sync();
                var temp = new File(folder, name + ".part");
                try (var out = new FileOutputStream(temp)) {
                    out.write(body);
                    if (name.endsWith(".json")) out.getFD().sync();
                }
                Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }

        public long free() {
            return folder.getUsableSpace();
        }

        public void close() throws IOException {
            for (var out : journals.values()) out.close();
        }
    }
}
