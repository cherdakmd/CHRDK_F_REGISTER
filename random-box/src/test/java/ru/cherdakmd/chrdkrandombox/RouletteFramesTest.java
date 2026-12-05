package ru.cherdakmd.chrdkrandombox;

import java.util.List;

public final class RouletteFramesTest {
    private static void check(boolean v, String m) { if (!v) throw new AssertionError(m); }
    private static void invalid(Runnable op) {
        try { op.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("expected invalid input");
    }
    public static void main(String[] args) {
        var frames = RouletteFrames.build("frozen-prize", List.of("artifact", "curse", "diamonds"));
        check(frames.size() == RouletteFrames.FRAMES, "frame count");
        int previous = 0;
        for (int i = 0; i < frames.size(); i++) {
            var f = frames.get(i);
            check(f.icons().size() == RouletteFrames.WINDOW, "window width");
            check(f.delayTicks() >= previous, "no speedup");
            previous = f.delayTicks();
            if (i > 0) for (int s = 0; s < RouletteFrames.WINDOW - 1; s++)
                check(frames.get(i - 1).icons().get(s + 1).equals(f.icons().get(s)), "continuous tape");
        }
        check(frames.get(frames.size() - 1).icons().get(RouletteFrames.CENTER).equals("frozen-prize"), "frozen prize under pointer");
        invalid(() -> RouletteFrames.build("bad/name", List.of("safe")));
        invalid(() -> RouletteFrames.build("safe", List.of()));
        invalid(() -> RouletteFrames.build("safe", List.of("bad/name")));
        try { frames.get(0).icons().set(0, "unsafe"); throw new AssertionError("mutable frame"); }
        catch (UnsupportedOperationException expected) { }
        System.out.println("Random box roulette: frozen result, continuous tape, deceleration and immutable frames OK");
    }
}
