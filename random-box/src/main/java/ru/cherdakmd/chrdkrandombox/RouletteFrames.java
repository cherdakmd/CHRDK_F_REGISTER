package ru.cherdakmd.chrdkrandombox;

import java.util.ArrayList;
import java.util.List;

/** Pure visual timeline. It neither chooses the actual outcome nor grants anything. */
public final class RouletteFrames {
    public static final int WINDOW = 7;
    public static final int CENTER = WINDOW / 2;
    public static final int FRAMES = 40;

    /** Display IDs only. delayTicks is the time this frame remains on screen. */
    public record Frame(List<String> icons, int delayTicks) {
        public Frame { icons = List.copyOf(icons); }
    }

    /**
     * The caller must pass an already durably frozen outcome. Filler is decorative;
     * it MUST NOT be used for actual selection, eligibility, or reward delivery.
     */
    public static List<Frame> build(String frozenOutcome, List<String> filler) {
        validateId(frozenOutcome);
        List<String> decorations = List.copyOf(filler);
        if (decorations.isEmpty() || decorations.size() > 512) throw new IllegalArgumentException("invalid filler");
        decorations.forEach(RouletteFrames::validateId);
        List<String> tape = new ArrayList<>(FRAMES + WINDOW - 1);
        for (int i = 0; i < FRAMES + WINDOW - 1; i++) tape.add(decorations.get(i % decorations.size()));
        tape.set(FRAMES - 1 + CENTER, frozenOutcome);
        List<Frame> result = new ArrayList<>(FRAMES);
        for (int i = 0; i < FRAMES; i++) {
            int delay = i < 16 ? 2 : i < 26 ? 3 : i < 32 ? 5 : i < 36 ? 8 : i < 39 ? 12 : 16;
            result.add(new Frame(tape.subList(i, i + WINDOW), delay));
        }
        return List.copyOf(result);
    }

    private static void validateId(String id) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,63}"))
            throw new IllegalArgumentException("invalid display id");
    }
    private RouletteFrames() { }
}
