package com.biolab.microscopequest;

/** Past-only confirmation for the current microscope workflow step. */
final class ActionConfirmation {
    private static final long WINDOW_MS = 8000;
    private static final float STRONG_SCORE = .85f;
    private static final float STRONG_MARGIN = .30f;

    private int step = -1;
    private int matchingResponses = 0;
    private long lastMatchingMs = -1;

    void reset() {
        step = -1;
        matchingResponses = 0;
        lastMatchingMs = -1;
    }

    boolean observe(int currentStep, boolean matches, boolean conflicts,
                    float score, float margin, long nowMs) {
        if (step != currentStep) {
            reset();
            step = currentStep;
        }
        if (!matches) {
            if (conflicts) reset();
            return false;
        }
        // The eight-frame model window already contains temporal evidence.
        // Eyepiece and objective transitions can be short.
        if (currentStep == 0 || currentStep == 4) return true;
        // A single very strong stage movement can complete a step. We keep
        // the slide-clamp step at two responses because planar cross-class
        // false positives remained on the desktop development set.
        if ((currentStep == 2 || currentStep == 3)
                && score >= STRONG_SCORE && margin >= STRONG_MARGIN) return true;
        if (lastMatchingMs < 0 || nowMs - lastMatchingMs > WINDOW_MS)
            matchingResponses = 0;
        lastMatchingMs = nowMs;
        matchingResponses++;
        return matchingResponses >= 2;
    }
}
