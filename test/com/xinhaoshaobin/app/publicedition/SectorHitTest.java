package com.xinhaoshaobin.app.publicedition;

/** Pure checks for 工参 sector hit-testing, red selection precedence and nearest-cell ranking. */
public class SectorHitTest {
    static int checks;

    static void check(String what, boolean ok) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    static float dx(float deg, float radius) {
        return (float) (Math.sin(Math.toRadians(deg)) * radius);
    }

    static float dy(float deg, float radius) {
        return (float) (-Math.cos(Math.toRadians(deg)) * radius);
    }

    static boolean hit(float deg, float radius, int az) {
        return SectorHit.contains(dx(deg, radius), dy(deg, radius), 70f, az, 17.5f, 0f, 0f);
    }

    public static void main(String[] args) {
        // This is the exact field failure: click at 19.4° inside the az=30° wedge must not
        // be accepted by the az=150° sibling.  The old abs() placement made its "diff"
        // negative and let it pass the angle test.
        check("angle diff to 30", Math.abs(SectorHit.angleDifference(dx(19.4f, 30f), dy(19.4f, 30f), 30) - 10.6f) < 0.01f);
        check("angle diff to 150 is 130.6", Math.abs(SectorHit.angleDifference(dx(19.4f, 30f), dy(19.4f, 30f), 150) - 130.6f) < 0.01f);
        check("19.4 falls in az 30 wedge", hit(19.4f, 30f, 30));
        check("19.4 rejected by az 150 wedge", !hit(19.4f, 30f, 150));
        check("19.4 rejected by az 260 wedge", !hit(19.4f, 30f, 260));

        // Main directions and wrap across 0°/360°.
        check("north in az 0", hit(0f, 30f, 0));
        check("east in az 90", hit(90f, 30f, 90));
        check("south in az 180", hit(180f, 30f, 180));
        check("west in az 270", hit(270f, 30f, 270));
        check("355 in az 0 wedge", hit(355f, 30f, 0));
        check("5 in az 0 wedge", hit(5f, 30f, 0));
        check("5 rejected by az 180", !hit(5f, 30f, 180));

        // 65° lobe boundary: exact half angle accepted, just outside rejected.
        check("at 32.5 accepted", hit(32.5f, 30f, 0));
        check("at 32.6 rejected", !hit(32.6f, 30f, 0));

        // Radius boundaries, centre allowance and unknown-azimuth dot.
        check("at outer radius accepted", SectorHit.contains(0f, -70f, 70f, 0, 17.5f, 0f, 0f));
        check("outside radius rejected", !SectorHit.contains(0f, -70.1f, 70f, 0, 17.5f, 0f, 0f));
        check("inside inner radius any angle", SectorHit.contains(8f, 8f, 70f, 180, 17.5f, 0f, 0f));
        check("outside inner needs angle", !SectorHit.contains(15f, 10f, 70f, 180, 17.5f, 0f, 0f));
        check("unknown az dot accepted", SectorHit.contains(0f, 28f, 70f, -1, 17.5f, 0f, 0f));
        check("unknown az outside dot rejected", !SectorHit.contains(0f, 29.5f, 70f, -1, 17.5f, 0f, 0f));

        // Finger slop is only for the retry pass and must not steal a strict wedge hit.
        check("outside radius needs slop", !SectorHit.contains(0f, -80f, 70f, 0, 17.5f, 0f, 0f));
        check("radius slop accepted", SectorHit.contains(0f, -80f, 70f, 0, 17.5f, 15f, 0f));
        check("angle slop only on retry", !hit(35f, 30f, 0)
                && SectorHit.contains(dx(35f, 30f), dy(35f, 30f), 70f, 0, 17.5f, 0f, 6f));

        // Last-drawn wins: selected red > serving gold > 5G green > 4G blue.
        check("LTE lowest", SectorHit.drawOrder(false, false, false) == 0);
        check("NR over LTE", SectorHit.drawOrder(true, false, false) == 1);
        check("serving over NR", SectorHit.drawOrder(true, true, false) == 2);
        check("selected over serving", SectorHit.drawOrder(false, true, true) == 3);
        check("serving radius enlarged", SectorHit.outerRadius(70f, true, false) == 84f);
        check("selected radius enlarged", SectorHit.outerRadius(70f, false, true) == 84f);

        // Nearest-cell ranking: exclude self, sort by distance, break ties by cellId.
        int n = 5;
        double[] lat = {26.5, 26.5001, 26.502, 26.4999, 26.5};
        double[] lon = {107.9, 107.9, 107.9, 107.9, 107.9001};
        long[] id = {999, 20, 30, 10, 40};
        int[] pci = {0, 1, 2, 3, 4};
        int[] az = {-1, 30, 150, 260, 0};
        long[] node = {1, 2, 3, 4, 5};
        byte[] tech = {1, 0, 0, 1, 1};
        String[] name = {"self", "b", "c", "d", "e"};
        SiteGeo geo = new SiteGeo(n, lat, lon, id, pci, az, node, tech, name);
        int[] near = geo.nearest(0, 3);
        check("nearest count 3", near.length == 3);
        check("nearest order", near[0] == 4 && near[1] == 3 && near[2] == 1);
        check("nearest excludes self", near[0] != 0 && near[1] != 0 && near[2] != 0);
        check("nearest clamps to n-1", geo.nearest(0, 99).length == 4);
        check("nearest limit 1", geo.nearest(0, 1).length == 1 && geo.nearest(0, 1)[0] == 4);
        check("nearest bad self", geo.nearest(-1, 3).length == 0);
        check("nearest zero limit", geo.nearest(0, 0).length == 0);

        System.out.println("SECTOR HIT TESTS PASSED (" + checks + " checks)");
    }
}
