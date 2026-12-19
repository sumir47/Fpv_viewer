import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Strips the JVM MethodParameters attribute from .class files so older d8/R8
 * versions (e.g. build-tools 34.0.0) work cleanly with JDK 23 anonymous inner classes.
 */
public final class StripMethodParams {
    public static void main(String[] args) throws Exception {
        for (String arg : args) {
            Path p = Paths.get(arg);
            byte[] data = Files.readAllBytes(p);
            byte[] out = strip(data);
            if (out != null) {
                Files.write(p, out);
            }
        }
    }

    private static byte[] strip(byte[] b) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
        ByteArrayOutputStream bos = new ByteArrayOutputStream(b.length);
        DataOutputStream out = new DataOutputStream(bos);

        out.writeInt(in.readInt()); // magic
        out.writeShort(in.readUnsignedShort()); // minor
        out.writeShort(in.readUnsignedShort()); // major

        int cpCount = in.readUnsignedShort();
        out.writeShort(cpCount);
        String[] utf8 = new String[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = in.readUnsignedByte();
            out.writeByte(tag);
            switch (tag) {
                case 1: { // Utf8
                    String s = in.readUTF();
                    utf8[i] = s;
                    out.writeUTF(s);
                    break;
                }
                case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18:
                    copy(in, out, 4);
                    break;
                case 5: case 6:
                    copy(in, out, 8);
                    i++; // double/long take 2 slots
                    break;
                case 7: case 8: case 16: case 19: case 20:
                    copy(in, out, 2);
                    break;
                case 15:
                    copy(in, out, 3);
                    break;
                default:
                    throw new IOException("Unknown constant pool tag: " + tag);
            }
        }

        copy(in, out, 6); // access_flags, this_class, super_class
        int ifaceCount = in.readUnsignedShort();
        out.writeShort(ifaceCount);
        copy(in, out, ifaceCount * 2);

        boolean changed = false;
        // fields
        int fieldCount = in.readUnsignedShort();
        out.writeShort(fieldCount);
        for (int i = 0; i < fieldCount; i++) {
            copy(in, out, 6);
            changed |= copyAttrs(in, out, utf8);
        }
        // methods
        int methodCount = in.readUnsignedShort();
        out.writeShort(methodCount);
        for (int i = 0; i < methodCount; i++) {
            copy(in, out, 6);
            changed |= copyAttrs(in, out, utf8);
        }
        // class attrs
        changed |= copyAttrs(in, out, utf8);
        return changed ? bos.toByteArray() : null;
    }

    private static boolean copyAttrs(DataInputStream in, DataOutputStream out, String[] utf8) throws IOException {
        int count = in.readUnsignedShort();
        List<byte[]> kept = new ArrayList<>(count);
        boolean dropped = false;
        for (int i = 0; i < count; i++) {
            int nameIdx = in.readUnsignedShort();
            int len = in.readInt();
            byte[] payload = new byte[len];
            in.readFully(payload);
            if ("MethodParameters".equals(utf8[nameIdx])) {
                dropped = true;
            } else {
                ByteArrayOutputStream ab = new ByteArrayOutputStream(6 + len);
                DataOutputStream ad = new DataOutputStream(ab);
                ad.writeShort(nameIdx);
                ad.writeInt(len);
                ad.write(payload);
                kept.add(ab.toByteArray());
            }
        }
        out.writeShort(kept.size());
        for (byte[] a : kept) {
            out.write(a);
        }
        return dropped;
    }

    private static void copy(DataInputStream in, DataOutputStream out, int n) throws IOException {
        byte[] buf = new byte[n];
        in.readFully(buf);
        out.write(buf);
    }
}
