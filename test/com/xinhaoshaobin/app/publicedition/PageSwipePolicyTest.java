package com.xinhaoshaobin.app.publicedition;

/** Pure checks for the main-screen interactive page-swipe release policy. */
public class PageSwipePolicyTest {
    static int checks;

    static void same(String what, Object got, Object want) {
        if (!got.equals(want)) {
            throw new AssertionError(what + " got=" + got + " want=" + want);
        }
        checks++;
    }

    public static void main(String[] args) {
        same("left from slot1", PageSwipePolicy.targetFor(0, 3, -10f), 1);
        same("left from slot2", PageSwipePolicy.targetFor(1, 3, -10f), 2);
        same("left from last", PageSwipePolicy.targetFor(2, 3, -10f), -1);
        same("right from wifi", PageSwipePolicy.targetFor(2, 3, 10f), 1);
        same("right from slot2", PageSwipePolicy.targetFor(1, 3, 10f), 0);
        same("right from first", PageSwipePolicy.targetFor(0, 3, 10f), -1);
        same("zero offset", PageSwipePolicy.targetFor(1, 3, 0f), -1);
        same("bad current", PageSwipePolicy.targetFor(3, 3, -10f), -1);

        same("exact 22 percent", PageSwipePolicy.shouldCommit(1, -220f, 1000f, 0f, 1400f), true);
        same("below fraction at rest", PageSwipePolicy.shouldCommit(1, -219f, 1000f, 0f, 1400f), false);
        same("fast fling commits", PageSwipePolicy.shouldCommit(1, -50f, 1000f, -1400f, 1400f), true);
        same("fast reverse fling vetoes", PageSwipePolicy.shouldCommit(1, -50f, 1000f, 1400f, 1400f), false);
        same("slow fling no commit", PageSwipePolicy.shouldCommit(1, -50f, 1000f, -1399f, 1400f), false);
        same("rightward drag commits", PageSwipePolicy.shouldCommit(0, 220f, 1000f, 0f, 1400f), true);
        same("edge never commits", PageSwipePolicy.shouldCommit(-1, -500f, 1000f, -3000f, 1400f), false);
        same("zero width", PageSwipePolicy.shouldCommit(1, -500f, 0f, -3000f, 1400f), false);
        same("zero dx", PageSwipePolicy.shouldCommit(1, 0f, 1000f, -3000f, 1400f), false);
        System.out.println("PAGE SWIPE POLICY TESTS PASSED (" + checks + " checks)");
    }
}
