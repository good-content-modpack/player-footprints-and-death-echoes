import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

public final class VisualValidationCapture {
    private static final Rectangle WORLD_SAMPLE = new Rectangle(160, 90, 960, 540);
    private final Robot robot;
    private final HeldKeys keys;
    private final Rectangle screen;
    private final Path output;
    private final Path clientLog;

    private VisualValidationCapture(Path output, Path clientLog) throws Exception {
        this.robot = new Robot();
        this.robot.setAutoDelay(35);
        this.keys = new HeldKeys(robot::keyPress, robot::keyRelease);
        Dimension size = Toolkit.getDefaultToolkit().getScreenSize();
        this.screen = new Rectangle(size);
        this.output = output;
        this.clientLog = clientLog;
        Files.createDirectories(output);
    }

    private BufferedImage capture(String name) throws Exception {
        BufferedImage image = robot.createScreenCapture(screen);
        Path target = output.resolve(name);
        if (!ImageIO.write(image, "png", target.toFile()) || Files.size(target) < 10_000) {
            throw new IllegalStateException("Invalid screenshot: " + target);
        }
        return image;
    }

    private static double meanLuminance(BufferedImage image) {
        return meanLuminance(image, WORLD_SAMPLE);
    }

    private static double meanLuminance(BufferedImage image, Rectangle sample) {
        if (sample.isEmpty() || !new Rectangle(image.getWidth(), image.getHeight()).contains(sample))
            throw new IllegalStateException("Invalid visual evidence sample rectangle: " + sample);
        long samples = 0;
        double luminance = 0.0;
        int maxX = sample.x + sample.width;
        int maxY = sample.y + sample.height;
        for (int y = sample.y; y < maxY; y += 4) {
            for (int x = sample.x; x < maxX; x += 4) {
                int rgb = image.getRGB(x, y);
                int red = (rgb >>> 16) & 0xff;
                int green = (rgb >>> 8) & 0xff;
                int blue = rgb & 0xff;
                luminance += 0.2126 * red + 0.7152 * green + 0.0722 * blue;
                samples++;
            }
        }
        return luminance / samples;
    }

    static void assertOverlayTreatment(BufferedImage disabled, BufferedImage enabled) {
        if (disabled.getWidth() != 1280 || enabled.getWidth() != 1280 || disabled.getHeight() != 720 || enabled.getHeight() != 720)
            throw new IllegalStateException("Visual evidence requires the prepared 1280x720 viewport");
        Rectangle center = new Rectangle(400, 170, 480, 260);
        Rectangle leftEdge = new Rectangle(0, 160, 80, 320);
        Rectangle rightEdge = new Rectangle(1200, 160, 80, 320);
        double centerRatio = treatmentRatio(disabled, enabled, center);
        double leftRatio = treatmentRatio(disabled, enabled, leftEdge);
        double rightRatio = treatmentRatio(disabled, enabled, rightEdge);
        double edgeRatio = (leftRatio + rightRatio) / 2.0;
        // Sight fades the field, never the terrain. Before movement only the layer hint should appear here.
        int hintPixels = 0;
        for (int y = 46; y < 86; y++) for (int x = 12; x < 320; x++) {
            // Require new neutral white glyphs; blue sky alone can saturate the blue channel.
            int rgb = enabled.getRGB(x, y);
            int light = Math.min((rgb >>> 16) & 255, Math.min((rgb >>> 8) & 255, rgb & 255));
            int before = disabled.getRGB(x, y);
            int previous = Math.min((before >>> 16) & 255, Math.min((before >>> 8) & 255, before & 255));
            if (light >= 220 && light - previous > 48) hintPixels++;
        }
        if (hintPixels < 100 || centerRatio < 0.96 || centerRatio > 1.02 ||
            Math.abs(leftRatio - 1) > 0.04 || Math.abs(rightRatio - 1) > 0.04) {
            throw new IllegalStateException(
                "Trace Sight treatment is outside contrast bounds: hintPixels=" + hintPixels + ", centerRatio=" + centerRatio
                    + ", edgeRatio=" + edgeRatio + ", leftRatio=" + leftRatio + ", rightRatio=" + rightRatio
            );
        }
    }

    private static double treatmentRatio(BufferedImage disabled, BufferedImage enabled, Rectangle sample) {
        double reference = meanLuminance(disabled, sample);
        // Two equally unlit platform captures also have a perfect treatment ratio.
        // These three rectangles are on open ground at noon, before the walk.
        if (!Double.isFinite(reference) || reference < 32.0)
            throw new IllegalStateException("Underlit daylight fixture: luminance=" + reference + " in " + sample);
        double ratio = meanLuminance(enabled, sample) / reference;
        if (!Double.isFinite(ratio)) throw new IllegalStateException("Invalid treatment ratio in " + sample);
        return ratio;
    }

    private static void assertViewportPreserved(BufferedImage disabled, BufferedImage enabled) {
        double disabledLuminance = meanLuminance(disabled);
        double enabledLuminance = meanLuminance(enabled);
        if (disabledLuminance < 1.0 || enabledLuminance < disabledLuminance * 0.55) {
            throw new IllegalStateException(
                "Traces overlay blackened the world viewport: disabled=" + disabledLuminance
                    + ", enabled=" + enabledLuminance
            );
        }
    }

    static final class HeldKeys {
        private final java.util.function.IntConsumer press, release;
        private final java.util.LinkedHashSet<Integer> held = new java.util.LinkedHashSet<>();
        HeldKeys(java.util.function.IntConsumer press, java.util.function.IntConsumer release) { this.press = press; this.release = release; }
        void press(int key) { if (held.add(key)) press.accept(key); }
        void release(int key) { if (held.contains(key)) { release.accept(key); held.remove(key); } }
        void releaseAll() {
            var ordered = new java.util.ArrayList<>(held);
            java.util.Collections.reverse(ordered);
            Throwable failures = null;
            for (int key : ordered) {
                try { release(key); }
                catch (RuntimeException | Error failure) {
                    if (failures == null) failures = failure; else if (failures != failure) failures.addSuppressed(failure);
                }
            }
            rethrowCleanup(failures);
        }
    }

    private static void rethrowCleanup(Throwable failure) {
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
    }

    @FunctionalInterface interface CaptureAction { void run() throws Exception; }

    static void runWithInputCleanup(HeldKeys keys, CaptureAction capture, Runnable closeClient) throws Exception {
        Throwable primary = null;
        try { capture.run(); }
        catch (Exception | Error failure) { primary = failure; throw failure; }
        finally {
            Throwable cleanup = null;
            try { keys.releaseAll(); closeClient.run(); }
            catch (RuntimeException | Error failure) { cleanup = failure; }
            finally {
                try { keys.releaseAll(); }
                catch (RuntimeException | Error failure) {
                    if (cleanup == null) cleanup = failure; else if (cleanup != failure) cleanup.addSuppressed(failure);
                }
            }
            if (primary == null) rethrowCleanup(cleanup);
            else if (cleanup != null && cleanup != primary) primary.addSuppressed(cleanup);
        }
    }

    private void tap(int key) { keys.press(key); keys.release(key); }

    private void type(String value) {
        for (char c : value.toCharArray()) {
            boolean shifted = Character.isUpperCase(c);
            int key = KeyEvent.getExtendedKeyCodeForChar(shifted ? Character.toLowerCase(c) : c);
            if (key == KeyEvent.VK_UNDEFINED) throw new IllegalArgumentException("Unsupported character: " + c);
            if (shifted) keys.press(KeyEvent.VK_SHIFT);
            tap(key);
            if (shifted) keys.release(KeyEvent.VK_SHIFT);
        }
    }

    private void command(String command) throws InterruptedException {
        tap(KeyEvent.VK_SLASH);
        Thread.sleep(400);
        type(command.substring(1));
        tap(KeyEvent.VK_ENTER);
        Thread.sleep(3500);
    }

    private void commandFast(String command) throws InterruptedException {
        tap(KeyEvent.VK_SLASH);
        Thread.sleep(400);
        type(command.substring(1));
        tap(KeyEvent.VK_ENTER);
        Thread.sleep(700);
    }

    private int checkpoint() throws Exception { return Files.readString(clientLog).length(); }

    private void awaitFresh(int offset, Predicate<String> accepts, String stage) throws Exception {
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < deadline) {
            String log = Files.readString(clientLog);
            if (log.length() >= offset && accepts.test(log.substring(offset))) return;
            Thread.sleep(100);
        }
        throw new IllegalStateException("Timed out waiting for fresh " + stage + " evidence in " + clientLog);
    }

    private static final Pattern DISCONNECTED = Pattern.compile("\\bTRACES_VISUAL_DISCONNECTED annotation=([a-f0-9-]{36}) revision=([1-9][0-9]*)$");
    private static final Pattern CACHED = Pattern.compile("\\bTRACES_ANNOTATION_ECHO_CACHED annotation=([a-f0-9-]{36}) revision=([1-9][0-9]*) frames=[1-9][0-9]*$");
    private static final Pattern RENDERED = Pattern.compile("\\bTRACES_VISUAL_NOTE_ECHO annotation=([a-f0-9-]{36}) revision=([1-9][0-9]*) noteEchoes=1 edges=[1-9][0-9]*$");

    static boolean hasNoteEchoEvidence(String fresh) {
        String id = null, revision = null;
        var stored = new java.util.HashSet<String>();
        for (String line : fresh.split("\\R")) {
            var marker = DISCONNECTED.matcher(line);
            if (marker.find()) { id = marker.group(1); revision = marker.group(2); continue; }
            var cached = CACHED.matcher(line);
            if (cached.find()) { stored.add(cached.group(1) + ":" + cached.group(2)); continue; }
            var rendered = RENDERED.matcher(line);
            if (rendered.find() && rendered.group(1).equals(id) && rendered.group(2).equals(revision)
                    && stored.contains(id + ":" + revision)) return true;
        }
        return false;
    }

    static boolean hasOccluderEvidence(String fresh) {
        return ordered(fresh, "TRACES_VISUAL_OCCLUDER x=-1..1 y=101..103 z=1",
                "TRACES_VISUAL_CLIENT_BLOCKER x=-1..1 y=101..103 z=1 visible=true");
    }

    static boolean hasEditorEvidence(String fresh) {
        return ordered(fresh, "TRACES_VISUAL_EDITOR_OPENED key=78", "TRACES_VISUAL_EDITOR_RENDERED overlaySuppressed=true");
    }

    private static boolean ordered(String fresh, String first, String second) {
        boolean seen = false;
        for (String line : fresh.split("\\R")) {
            if (line.equals(first) || line.endsWith(" " + first)) seen = true;
            if (seen && (line.equals(second) || line.endsWith(" " + second))) return true;
        }
        return false;
    }

    private void awaitClientPayload() throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (Files.exists(clientLog)) {
                String log = Files.readString(clientLog);
                if (log.contains("TRACES_VISUAL_READY") && log.contains("annotations=1")) return;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Timed out waiting for client payload readiness in " + clientLog);
    }

    private void awaitPlayerCapture() throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (Files.exists(clientLog)) {
                String log = Files.readString(clientLog);
                int verified = log.lastIndexOf("TRACES_PLAYER_CAPTURE_VERIFIED");
                if (verified >= 0 && log.substring(verified).contains("TRACES_MVP_ACCEPTED")
                    && log.substring(verified).contains("notes=0")
                    && Pattern.compile("TRACES_MVP_RENDER [^\\n]*fieldSurfaces=[1-9][0-9]*").matcher(log.substring(verified)).find()) return;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Timed out waiting for player-generated trace payload in " + clientLog);
    }

    private void captureSequence() throws Exception {
        Thread.sleep(2500);
        command("/footprintsanddeathechoes dev preparecapture");
        Thread.sleep(1000);
        BufferedImage overlayOff = capture("01-overlay-off.png");
        tap(KeyEvent.VK_G);
        Thread.sleep(3500);
        BufferedImage overlayTreatment = capture("02-overlay-treatment.png");
        assertViewportPreserved(overlayOff, overlayTreatment);
        assertOverlayTreatment(overlayOff, overlayTreatment);
        tap(KeyEvent.VK_G);
        Thread.sleep(300);
        keys.press(KeyEvent.VK_S);
        Thread.sleep(650);
        keys.release(KeyEvent.VK_S);
        command("/footprintsanddeathechoes dev captureyaw 17");
        keys.press(KeyEvent.VK_S);
        Thread.sleep(650);
        keys.release(KeyEvent.VK_S);
        command("/footprintsanddeathechoes dev captureyaw 33");
        keys.press(KeyEvent.VK_S);
        keys.press(KeyEvent.VK_D);
        Thread.sleep(850);
        keys.release(KeyEvent.VK_D);
        keys.release(KeyEvent.VK_S);
        command("/footprintsanddeathechoes dev captureyaw 58");
        keys.press(KeyEvent.VK_S);
        keys.press(KeyEvent.VK_D);
        Thread.sleep(850);
        keys.release(KeyEvent.VK_D);
        keys.release(KeyEvent.VK_S);
        command("/footprintsanddeathechoes dev verifycapture");
        command("/footprintsanddeathechoes dev captureyaw 0");
        tap(KeyEvent.VK_G);
        awaitPlayerCapture();
        Thread.sleep(1500);
        BufferedImage overlayOn = capture("03-player-generated-fields.png");
        assertViewportPreserved(overlayOff, overlayOn);
        command("/footprintsanddeathechoes dev fixture");
        awaitClientPayload();
        command("/footprintsanddeathechoes dev connected");
        Thread.sleep(2500);
        capture("04-annotation-on-trail.png");
        keys.press(KeyEvent.VK_W);
        keys.press(KeyEvent.VK_D);
        Thread.sleep(650);
        keys.release(KeyEvent.VK_D);
        Thread.sleep(1450);
        keys.release(KeyEvent.VK_W);
        Thread.sleep(2500);
        Thread.sleep(1500);
        capture("04b-walked-trail.png");
        int beforeDisconnect = checkpoint();
        commandFast("/footprintsanddeathechoes dev disconnected");
        awaitFresh(beforeDisconnect, VisualValidationCapture::hasNoteEchoEvidence, "annotation echo playback");
        capture("05-annotation-off-trail.png");
        int beforeOcclusion = checkpoint();
        command("/footprintsanddeathechoes dev occlusion");
        awaitFresh(beforeOcclusion, VisualValidationCapture::hasOccluderEvidence, "client-visible occluder");
        capture("06-depth-occlusion.png");
        int beforeEditor = checkpoint();
        tap(KeyEvent.VK_N);
        awaitFresh(beforeEditor, VisualValidationCapture::hasEditorEvidence, "annotation editor render");
        capture("07-annotation-editor.png");
    }

    private void run() throws Exception {
        runWithInputCleanup(keys, this::captureSequence, () -> {
            tap(KeyEvent.VK_ESCAPE);
            keys.press(KeyEvent.VK_ALT);
            tap(KeyEvent.VK_F4);
            keys.release(KeyEvent.VK_ALT);
        });
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("usage: VisualValidationCapture <output-dir> <client-log>");
        new VisualValidationCapture(Path.of(args[0]), Path.of(args[1])).run();
    }
}
