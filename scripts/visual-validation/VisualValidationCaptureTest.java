import static org.junit.jupiter.api.Assertions.*;

import java.awt.Color;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Test;

class VisualValidationCaptureTest {
    private static BufferedImage viewport(int width, int height, Color color) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        return image;
    }

    @Test void interruptedCaptureReleasesHeldKeysBeforeClosingAndCleansCloseModifiers() {
        var actions = new java.util.ArrayList<String>();
        var keys = new VisualValidationCapture.HeldKeys(k -> actions.add("press " + k), k -> actions.add("release " + k));
        var interrupted = new InterruptedException("capture canceled");
        var failure = new IllegalStateException("close key failed");
        assertSame(interrupted, assertThrows(InterruptedException.class, () ->
            VisualValidationCapture.runWithInputCleanup(keys, () -> { keys.press(1); keys.press(2); throw interrupted; },
                    () -> { actions.add("close"); keys.press(3); throw failure; })));
        assertEquals(java.util.List.of("press 1", "press 2", "release 2", "release 1", "close", "press 3", "release 3"), actions);
        assertArrayEquals(new Throwable[]{failure}, interrupted.getSuppressed());
    }

    @Test void luminanceControlsRejectTruncatedViewportAndBlackReferenceEdges() {
        var off = viewport(1280, 720, new Color(150, 150, 150));
        var on = viewport(1280, 720, new Color(100, 100, 100));
        var graphics = on.createGraphics();
        graphics.setColor(new Color(145, 145, 145));
        graphics.fillRect(400, 170, 480, 260);
        graphics.dispose();
        assertThrows(IllegalStateException.class, () -> VisualValidationCapture.assertOverlayTreatment(off, on));
        graphics = on.createGraphics();
        graphics.setColor(new Color(150, 150, 150));
        graphics.fillRect(0, 0, 1280, 720);
        assertThrows(IllegalStateException.class, () -> VisualValidationCapture.assertOverlayTreatment(off, on));
        graphics.setColor(Color.WHITE);
        graphics.fillRect(20, 54, 140, 10);
        graphics.dispose();
        assertDoesNotThrow(() -> VisualValidationCapture.assertOverlayTreatment(off, on));
        assertThrows(IllegalStateException.class, () -> VisualValidationCapture.assertOverlayTreatment(viewport(600, 720, Color.WHITE), on));
        graphics = off.createGraphics();
        graphics.setColor(Color.BLACK);
        graphics.fillRect(1200, 160, 80, 320);
        graphics.dispose();
        assertThrows(IllegalStateException.class, () -> VisualValidationCapture.assertOverlayTreatment(off, on));
    }

    @Test void matchingDarkTerrainFailsEvenWithAVisibleLayerHint() {
        var off = viewport(1280, 720, new Color(10, 10, 10));
        var on = viewport(1280, 720, new Color(10, 10, 10));
        var graphics = on.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(20, 54, 140, 10);
        graphics.dispose();
        var error = assertThrows(IllegalStateException.class, () -> VisualValidationCapture.assertOverlayTreatment(off, on));
        assertTrue(error.getMessage().contains("Underlit daylight fixture"));
    }

    @Test void echoEvidenceRequiresFreshMatchingCacheThenRenderedVersionAndExactCount() {
        String first = "aFFFFFFF-0000-0000-0000-000000000001".toLowerCase(java.util.Locale.ROOT);
        String second = "bfffffff-0000-0000-0000-000000000011";
        String marker = "TRACES_VISUAL_DISCONNECTED annotation=" + first + " revision=2\n";
        String cache = "TRACES_ANNOTATION_ECHO_CACHED annotation=" + first + " revision=2 frames=3\n";
        String render = "TRACES_VISUAL_NOTE_ECHO annotation=" + first + " revision=2 noteEchoes=1 edges=2\n";
        assertTrue(VisualValidationCapture.hasNoteEchoEvidence(marker + cache + render));
        assertTrue(VisualValidationCapture.hasNoteEchoEvidence(cache + marker + render));
        assertFalse(VisualValidationCapture.hasNoteEchoEvidence(cache + render + marker));
        assertFalse(VisualValidationCapture.hasNoteEchoEvidence(marker + render + cache));
        assertFalse(VisualValidationCapture.hasNoteEchoEvidence(marker + cache.replace(first, second) + render));
        assertFalse(VisualValidationCapture.hasNoteEchoEvidence(marker + cache + render.replace("noteEchoes=1 ", "noteEchoes=10 ")));
        assertFalse(VisualValidationCapture.hasNoteEchoEvidence(marker + cache + render.replace("revision=2", "revision=20")));
    }

    @Test void occluderAndEditorAreNotQualifiedByAnOldImageOrGenericChatSuppression() {
        String command = "TRACES_VISUAL_OCCLUDER x=-1..1 y=101..103 z=1\n";
        String render = "TRACES_VISUAL_CLIENT_BLOCKER x=-1..1 y=101..103 z=1 visible=true\n";
        assertTrue(VisualValidationCapture.hasOccluderEvidence(command + render));
        assertFalse(VisualValidationCapture.hasOccluderEvidence(render + command));
        assertFalse(VisualValidationCapture.hasOccluderEvidence(command));
        String opened = "TRACES_VISUAL_EDITOR_OPENED key=78\n";
        String editor = "TRACES_VISUAL_EDITOR_RENDERED overlaySuppressed=true\n";
        assertTrue(VisualValidationCapture.hasEditorEvidence(opened + editor));
        assertFalse(VisualValidationCapture.hasEditorEvidence(editor + opened));
        assertFalse(VisualValidationCapture.hasEditorEvidence(opened + "TRACES_SIGHT_OVERLAY_TARGET active=false screenOpen=true\n"));
    }
}
