import io.github.shaonialife.carptocar.audio.OboeSpeechResampler;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

// A fresh JVM loads exactly one implementation under the app's original JNI name.
public class NavProbe {
    static final int BLOCK = 1024;
    static final long PERIOD_NS = 32_000_000L;
    static final Path INPUT = Path.of(".tools/nav-bench/input");

    static List<byte[]> blocks(Path file) throws Exception {
        byte[] pcm = Files.readAllBytes(file);
        List<byte[]> chunks = new ArrayList<>();
        for (int i = 0; i < pcm.length; i += BLOCK) {
            chunks.add(Arrays.copyOfRange(pcm, i, Math.min(i + BLOCK, pcm.length)));
        }
        return chunks;
    }

    static void render(OboeSpeechResampler r, Path file, Path out) throws Exception {
        r.reset();
        var result = new ByteArrayOutputStream();
        for (byte[] pcm : blocks(file)) {
            ByteBuffer data = r.process(pcm, 16000, 1);
            byte[] copy = new byte[data.remaining()];
            data.get(copy);
            result.write(copy);
        }
        Files.write(out.resolve(file.getFileName()), result.toByteArray());
    }

    static long measure(OboeSpeechResampler r, byte[] block) {
        long start = System.nanoTime();
        r.process(block, 16000, 1);
        return System.nanoTime() - start;
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        try (var r = new OboeSpeechResampler()) {
            if (mode.equals("cold") || mode.equals("warm")) {
                byte[] zero = new byte[BLOCK];
                byte[] first = blocks(INPUT.resolve("voice1-1.pcm")).stream()
                        .filter(b -> b.length == BLOCK && !Arrays.equals(zero, b)).findFirst().orElseThrow();
                // Start after JVM startup, constructing the Kotlin wrapper and reading the file.
                long init = mode.equals("warm") ? measure(r, zero) : 0;
                long voice = measure(r, first);
                System.out.println(init + "," + voice);
                return;
            }

            List<List<byte[]>> voices = new ArrayList<>();
            try (var files = Files.list(INPUT)) {
                for (Path file : files.sorted().toList()) {
                    if (mode.equals("render")) render(r, file, Path.of(args[1]));
                    else if (file.getFileName().toString().startsWith("voice")) voices.add(blocks(file));
                }
            }
            if (mode.equals("render")) return;
            boolean paced = mode.equals("paced");
            for (int i = 0; i < 1000; i++) r.process(voices.get(0).get(0), 16000, 1);
            StringBuilder rows = new StringBuilder(500000);
            long due = System.nanoTime();
            // The paced run uses two complete prompts. The burst run repeats the corpus.
            for (int i = 0; i < (paced ? 2 : 10 * voices.size()); i++) {
                r.reset();
                boolean start = true;
                for (byte[] block : voices.get(i % voices.size())) {
                    if (paced) {
                        long left;
                        while ((left = due - System.nanoTime()) > 0) LockSupport.parkNanos(left);
                    }
                    long t = System.nanoTime();
                    r.process(block, 16000, 1);
                    long end = System.nanoTime();
                    if (block.length == BLOCK) {
                        rows.append(start ? "reset" : "stream").append(',').append(end - t)
                                .append(',').append(paced ? end - due : 0).append('\n');
                    }
                    due += PERIOD_NS * block.length / BLOCK;
                    start = false;
                }
            }
            System.out.print(rows);
        }
    }
}
