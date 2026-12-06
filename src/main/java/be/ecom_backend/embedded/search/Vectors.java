package be.ecom_backend.embedded.search;

import java.util.StringJoiner;

public final class Vectors {
    private Vectors() {}
    public static String toPg(float[] v) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        for (float f : v) j.add(Float.toString(f));
        return j.toString();
    }
}
