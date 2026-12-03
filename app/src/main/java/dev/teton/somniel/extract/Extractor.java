package dev.teton.somniel.extract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Builds the game data Somniel runs from out of the user's own files: the Engage base game NSP, the 2.0 update NSP and
 * prod.keys (plus title.keys if the ticket cannot supply the title key).
 *
 *   outDir/exefs/{rtld,main,subsdk0,sdk,main.npdm}   from the update's program NCA (the base's if the update has none)
 *   outDir/romfs.bin                                  the base RomFS with the update's BKTR patch applied
 *
 * Both are written under temporary names and renamed at the end, so an interrupted run leaves no half-written data.
 * Pure Java (no Android classes): tools/extract_test checks it on a PC against a known-good extraction.
 */
public final class Extractor {
    public interface Progress {
        void update(String stage, long done, long total);

        boolean cancelled();
    }

    private Extractor() {}

    /** keyFiles: prod.keys and/or title.keys streams. Closes nothing: the caller owns the streams and the sources. */
    public static void run(Source baseNsp, Source updateNsp, InputStream[] keyFiles, File outDir, Progress p) throws IOException {
        Keys keys = new Keys();
        for (InputStream in : keyFiles) keys.load(in);

        p.update("Reading the game files", 0, 0);
        Pfs0 base = new Pfs0(baseNsp), upd = new Pfs0(updateNsp);
        Tickets baseTik = readTickets(base), updTik = readTickets(upd);
        Nca.TitleKeys tk = rid -> {
            byte[] t = baseTik.keys.get(rid);
            if (t == null) t = updTik.keys.get(rid);
            return t != null ? t : keys.find(rid);
        };
        Nca baseProg = findProgram(base, baseTik, keys, tk, "base game");
        Nca updProg = findProgram(upd, updTik, keys, tk, "update");

        // exefs: from the update's program NCA (section 0)
        File exefsPart = new File(outDir, "exefs.part");
        deleteTree(exefsPart);
        if (!exefsPart.mkdirs()) throw new IOException("cannot create " + exefsPart);
        Nca.Section ex = updProg.sections[0] != null ? updProg.sections[0] : baseProg.sections[0];
        Nca exNca = updProg.sections[0] != null ? updProg : baseProg;
        if (ex == null || ex.fsType != 1) throw new ExtractException("The program NCA has no exefs section.");
        long[] r = Nca.pfs0Data(ex);
        Pfs0 exefs = new Pfs0(new Source.Slice(exNca.open(ex), r[0], r[1]));
        for (Pfs0.Entry e : exefs.entries) {
            copy(exefs.open(e), new File(exefsPart, e.name), e.size, null, null);
        }
        checkExefs(exefsPart);

        // romfs: the base section patched by the update's BKTR section
        Nca.Section baseRom = romSection(baseProg), updRom = romSection(updProg);
        if (baseRom == null || updRom == null) throw new ExtractException("A program NCA has no RomFS section.");
        Source baseSec = baseProg.open(baseRom);
        Source patched = updRom.encType == 4 ? updProg.openPatch(updRom, baseSec) : updProg.open(updRom);
        long[] data = Nca.ivfcData(updRom);
        File romPart = new File(outDir, "romfs.bin.part");
        if (outDir.getUsableSpace() < data[1] + (512L << 20))
            throw new ExtractException(String.format("Not enough free storage: %.1f GB are needed, %.1f GB are free.",
                    (data[1] + (512L << 20)) / 1e9, outDir.getUsableSpace() / 1e9));
        copy(new Source.Slice(patched, data[0], data[1]), romPart, data[1], p, "Writing the game data");
        byte[] head = new byte[8];
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(romPart, "r")) {
            f.readFully(head);
        }
        if (ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getLong() != 0x50)
            throw new ExtractException("The rebuilt RomFS has a bad header: the base game and the update do not match.");

        File exefsDir = new File(outDir, "exefs"), romFile = new File(outDir, "romfs.bin");
        deleteTree(exefsDir);
        romFile.delete();
        if (!exefsPart.renameTo(exefsDir) || !romPart.renameTo(romFile)) throw new IOException("cannot move the finished data into place");
        p.update("Done", data[1], data[1]);
    }

    private static Nca.Section romSection(Nca n) {
        for (Nca.Section s : n.sections) if (s != null && s.fsType == 0) return s;
        return null;
    }

    private static void checkExefs(File dir) throws IOException {
        File main = new File(dir, "main");
        if (!main.isFile() || !new File(dir, "main.npdm").isFile()) throw new ExtractException("The exefs is missing main or main.npdm.");
        byte[] h = new byte[0x60];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(main))) {
            in.readFully(h);
        } catch (java.io.EOFException e) {
            throw new ExtractException("exefs/main is not an NSO.");
        }
        if (h[0] != 'N' || h[1] != 'S' || h[2] != 'O' || h[3] != '0') throw new ExtractException("exefs/main is not an NSO.");
        // Somniel's hooks and patches use fixed 2.0.0 code offsets, so any other version would crash at boot. This runs
        // before the RomFS is written, so a wrong update is refused in seconds rather than after ~20 GB.
        if (!java.util.Arrays.equals(java.util.Arrays.copyOfRange(h, 0x40, 0x60), MAIN_2_0_0_BUILD_ID))
            throw new ExtractException("The update is not Engage version 2.0.0 (build id " + Keys.hex(h, 0x40, 16)
                    + "). Somniel needs the 2.0.0 update (v327680); earlier updates such as 1.1 to 1.3 are not supported.");
    }

    /** The NSO build id (header 0x40, 32 bytes) of Engage 2.0.0's main; the same id as kMainBuildId in game_patches.c. */
    private static final byte[] MAIN_2_0_0_BUILD_ID = {
            (byte) 0x8c, 0x08, (byte) 0xb9, 0x71, (byte) 0x9e, 0x08, 0x5f, (byte) 0x91,
            (byte) 0x84, 0x7b, 0x5e, 0x0f, (byte) 0x93, 0x5d, (byte) 0x94, (byte) 0x88,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    private static Nca findProgram(Pfs0 nsp, Tickets tickets, Keys keys, Nca.TitleKeys tk, String what) throws IOException {
        IOException first = null;
        for (Pfs0.Entry e : nsp.entries) {
            if (!e.name.endsWith(".nca") || e.name.endsWith(".cnmt.nca")) continue;
            try {
                Nca n = new Nca(nsp.open(e), keys, tk);
                if (n.contentType == Nca.TYPE_PROGRAM) return n;
            } catch (Nca.NoTitleKey ex) {
                if (first == null) first = noTitleKey(ex.rightsId, tickets, what);
            } catch (ExtractException ex) {
                if (first == null) first = ex;
            }
        }
        if (first != null) throw first;
        throw new ExtractException("The " + what + " NSP has no program content.");
    }

    /** One NSP's tickets: the usable title keys, and what was wrong with the rest (for the error message). */
    private static final class Tickets {
        final Map<String, byte[]> keys = new HashMap<>(); // common tickets: encrypted title key by rights id
        final Set<String> personalized = new HashSet<>(); // rights ids whose ticket is tied to the console it came from
        int count;      // .tik entries in the NSP
        int unreadable; // .tik entries with an unexpected size or signature type
    }

    /** Personalized tickets cannot be used: their title key is RSA-wrapped with the dumping console's own key. */
    private static Tickets readTickets(Pfs0 nsp) throws IOException {
        Tickets out = new Tickets();
        for (Pfs0.Entry e : nsp.entries) {
            if (!e.name.endsWith(".tik")) continue;
            out.count++;
            if (e.size < 0x2C0 || e.size > 0x4000) {
                out.unreadable++;
                continue;
            }
            byte[] t = new byte[(int) e.size];
            nsp.open(e).readFully(0, t, 0, t.length);
            ByteBuffer b = ByteBuffer.wrap(t).order(ByteOrder.LITTLE_ENDIAN);
            int sig = b.getInt(0);
            int sigSize = (sig == 0x10000 || sig == 0x10003) ? 0x200 : (sig == 0x10001 || sig == 0x10004) ? 0x100
                    : (sig == 0x10002 || sig == 0x10005) ? 0x3C : -1;
            int body = (4 + sigSize + 0x3F) & ~0x3F;
            if (sigSize < 0 || body + 0x170 > t.length) {
                out.unreadable++;
                continue;
            }
            String rid = Keys.hex(t, body + 0x160, 16);
            if ((t[body + 0x141] & 0xff) != 0) {
                out.personalized.add(rid);
                continue;
            }
            byte[] key = new byte[16];
            System.arraycopy(t, body + 0x40, key, 0, 16);
            out.keys.put(rid, key);
        }
        return out;
    }

    /** Says which NSP lacks the title key, why its ticket did not supply it, and how to get one that does. */
    private static ExtractException noTitleKey(String rid, Tickets t, String what) {
        String why;
        if (t.personalized.contains(rid))
            why = "its ticket is personalized (tied to the console it was dumped from), so it cannot be used on another device";
        else if (t.count == 0)
            why = "it contains no ticket (.tik file); it was probably dumped as a ticket-less NSP";
        else if (t.unreadable > 0)
            why = "its ticket could not be read; the NSP may be damaged or not a standard dump";
        else
            why = "its ticket is for a different title, so this NSP is probably not the Engage " + what;
        String titleId = rid.substring(0, 16).toUpperCase(java.util.Locale.ROOT);
        return new ExtractException("The " + what + " NSP cannot be decrypted (title " + titleId + "): " + why
                + ", and your title.keys has no key for rights id " + rid + ".\n\nTo fix it, dump the " + what + " again with nxdumptool with \"Remove console specific data\" turned on and \"Generate ticket-less dump\" "
                + "turned off, or also select the title.keys file that Lockpick_RCM dumps from the console that owns the game.");
    }

    private static void copy(Source from, File to, long size, Progress p, String stage) throws IOException {
        byte[] buf = new byte[8 << 20];
        long done = 0;
        long t0 = System.nanoTime();
        try (OutputStream out = new FileOutputStream(to)) {
            while (done < size) {
                if (p != null && p.cancelled()) throw new IOException("Cancelled");
                int n = (int) Math.min(buf.length, size - done);
                from.readFully(done, buf, 0, n);
                out.write(buf, 0, n);
                done += n;
                if (p != null) p.update(stage, done, size);
            }
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
