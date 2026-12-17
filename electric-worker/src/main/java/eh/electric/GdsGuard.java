package eh.electric;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Small, closed GDSII exchange profile: one structure, known layers, 1 nm DBU, no references or properties. */
public final class GdsGuard {
    private static final Set<Integer> LAYERS = Set.of(25,41,42,43,44,45,46,49,50,51);
    private static final String UNITS = "3e4189374bc6a7f03944b82fa09b5a53";
    public record Rect(int layer, int x0, int y0, int x1, int y1) {}
    private final ByteBuffer input;

    private GdsGuard(byte[] data) throws IOException {
        if (data.length < 100 || data.length > 4 * 1024 * 1024) throw new IOException("Invalid GDSII size");
        input = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
    }

    private ByteBuffer record(int type, int format, int size) throws IOException {
        if (input.remaining() < 4) throw new IOException("Truncated GDSII record");
        int length = Short.toUnsignedInt(input.getShort()) - 4;
        if (input.get() != type || input.get() != format || length < 0 || (length & 1) != 0 ||
                length > input.remaining() || (size >= 0 && length != size)) {
            throw new IOException("Unexpected GDSII record, expected " + type);
        }
        var body = input.slice().limit(length);
        input.position(input.position() + length);
        return body;
    }

    private void identifier(int record) throws IOException {
        var buffer = record(record, 6, -1);
        if (buffer.remaining() > 48 || buffer.remaining() < 2) throw new IOException("Invalid GDSII name");
        String text = StandardCharsets.US_ASCII.decode(buffer).toString();
        if (text.endsWith("\0")) text = text.substring(0, text.length()-1);
        if (!text.matches("[A-Za-z][A-Za-z0-9_]{0,47}")) throw new IOException("Unsupported GDSII identifier");
    }

    private Rect boundary() throws IOException {
        record(8,0,0);
        int layer = record(13,2,2).getShort();
        if (!LAYERS.contains(layer) || record(14,2,2).getShort() != 0) throw new IOException("Unsupported GDSII layer");
        var points = record(16,3,40);
        int[] x = new int[5], y = new int[5];
        for (int i = 0; i < 5; i++) {
            x[i] = points.getInt();
            y[i] = points.getInt();
            if (Math.abs((long)x[i]) > 20000000 || Math.abs((long)y[i]) > 20000000 || x[i] % 2 != 0 || y[i] % 2 != 0)
                throw new IOException("Coordinate outside the MoCMOS grid");
            if (i > 0 && ((x[i] == x[i-1]) == (y[i] == y[i-1]))) throw new IOException("Non-orthogonal boundary");
        }
        if (x[4] != x[0] || y[4] != y[0] || x[0] == x[2] || y[0] == y[2] || x[1] == x[3] || y[1] == y[3])
            throw new IOException("Expected a closed rectangle");
        record(17,0,0);
        return new Rect(layer, Math.min(x[0],x[2]), Math.min(y[0],y[2]), Math.max(x[0],x[2]), Math.max(y[0],y[2]));
    }

    private List<Rect> read() throws IOException {
        if (record(0,2,2).getShort() != 3) throw new IOException("Unsupported GDSII version");
        record(1,2,24);
        identifier(2);
        byte[] units = new byte[16];
        record(3,5,16).get(units);
        if (!HexFormat.of().formatHex(units).equals(UNITS)) throw new IOException("Unrecognized GDSII units");
        record(5,2,24);
        identifier(6);
        List<Rect> rectangles = new ArrayList<>();
        while (input.remaining() >= 4 && input.get(input.position()+2) == 8) {
            if (rectangles.size() >= 32768) throw new IOException("GDSII shape limit exceeded");
            rectangles.add(boundary());
        }
        if (rectangles.isEmpty()) throw new IOException("Empty GDSII");
        record(7,0,0);
        record(4,0,0);
        while (input.hasRemaining()) if (input.get() != 0) throw new IOException("Trailing data after ENDLIB");
        rectangles.sort(Comparator.comparingInt(Rect::layer).thenComparingInt(Rect::x0).thenComparingInt(Rect::y0)
                .thenComparingInt(Rect::x1).thenComparingInt(Rect::y1));
        return List.copyOf(rectangles);
    }

    public static List<Rect> parse(byte[] data) throws IOException {
        return new GdsGuard(data).read();
    }
}
