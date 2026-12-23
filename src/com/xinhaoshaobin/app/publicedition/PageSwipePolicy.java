package com.xinhaoshaobin.app.publicedition;

/** Pure decision rules for the interactive main-screen page swipe. */
final class PageSwipePolicy {

    /** Commit once the finger has crossed this fraction of the page width. */
    static final float COMMIT_FRACTION = 0.22f;

    private PageSwipePolicy() {
    }

    /**
     * Adjacent page for a horizontal drag offset, or -1 at either edge/no movement.
     * A leftward offset (dx &lt; 0) targets the next page, mirroring a finger drag.
     */
    static int targetFor(int current, int count, float dx) {
        if (current < 0 || current >= count || dx == 0f) {
            return -1;
        }
        if (dx < 0f) {
            return current + 1 < count ? current + 1 : -1;
        }
        return current > 0 ? current - 1 : -1;
    }

    /**
     * A release commits when the drag covered at least 22% of one page width, or
     * when a fling of at least {@code flingVelocityPxPerSec} continues in the drag
     * direction.  A fast flick back toward zero must not commit the page.
     */
    static boolean shouldCommit(int target, float dx, float pageWidth,
                                float velocityPxPerSec, float flingVelocityPxPerSec) {
        if (target < 0 || pageWidth <= 0f || dx == 0f) {
            return false;
        }
        if (Math.abs(dx) >= pageWidth * COMMIT_FRACTION) {
            return true;
        }
        return Math.signum(velocityPxPerSec) == Math.signum(dx)
                && Math.abs(velocityPxPerSec) >= flingVelocityPxPerSec;
    }
}
