package fr.fastedit.edit;

import org.powernukkitx.block.BlockState;
import org.powernukkitx.registry.Registries;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import fr.fastedit.math.Vec3;

/**
 * History buffer keyed by <em>transaction</em>. A paste is streamed as many
 * internal segments but shares one transaction id, so a single {@code //undo}
 * reverts the whole structure at once.
 *
 * <p>Every entry is written to disk (one gzip file per segment, on a background
 * thread) instead of being kept on the heap: a 27M-block paste used to retain
 * several GB of {@link BlockChange}s and ran the server out of memory. Undo and
 * redo read one segment file at a time while streaming the replay.</p>
 */
public final class UndoBuffer {

    /** One stored segment. {@link #load()} reads it back from disk (call off the main thread). */
    public static final class Entry {
        private final String levelName;
        private final long txn;
        private final int count;
        private final CompletableFuture<Path> file;
        private int readers;
        private boolean doomed;

        Entry(String levelName, long txn, int count, CompletableFuture<Path> file) {
            this.levelName = levelName;
            this.txn = txn;
            this.count = count;
            this.file = file;
        }

        public String levelName() { return levelName; }
        public long txn() { return txn; }
        public int count() { return count; }

        public List<BlockChange> load() {
            return read(file.join(), count);
        }

        /** Keeps the file while a replay may still read it (an edit finishing meanwhile drops redo files). */
        public synchronized void retain() { readers++; }

        public void release() {
            boolean deleteNow;
            synchronized (this) {
                readers--;
                deleteNow = readers <= 0 && doomed;
            }
            if (deleteNow) deleteFile();
        }

        void delete() {
            boolean deleteNow;
            synchronized (this) {
                doomed = true;
                deleteNow = readers <= 0;
            }
            if (deleteNow) deleteFile();
        }

        private void deleteFile() {
            file.thenAccept(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        }
    }

    /** Disk budget: ~25 B per change after gzip → 60M changes ≈ 1.5 GB at most. */
    public static final long MAX_TOTAL_BLOCKS = 60_000_000L;

    private static final AtomicLong TXN = new AtomicLong(1);
    private static final AtomicLong FILE_SEQ = new AtomicLong(1);
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FastEdit-undo-writer");
        t.setDaemon(true);
        return t;
    });
    private static volatile Path directory;

    public static long nextTxn() { return TXN.getAndIncrement(); }

    /** Sets (and empties) the folder that holds undo files. History does not survive a restart. */
    public static void init(Path dir) {
        try {
            if (Files.isDirectory(dir)) {
                try (var files = Files.list(dir)) {
                    for (Path p : (Iterable<Path>) files::iterator) Files.deleteIfExists(p);
                }
            }
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        directory = dir;
    }

    private final Deque<Entry> undo = new ArrayDeque<>();
    private final Deque<Entry> redo = new ArrayDeque<>();
    private long undoBlocks;
    private long redoBlocks;

    public UndoBuffer() {}
    public UndoBuffer(int ignoredCapacity) {}

    /** Stores a finished segment. The changes are written to disk asynchronously. */
    public synchronized void push(String levelName, List<BlockChange> changes, long txn) {
        List<BlockChange> copy = List.copyOf(changes);
        CompletableFuture<Path> file = CompletableFuture.supplyAsync(() -> write(copy), WRITER);
        Entry e = new Entry(levelName, txn, copy.size(), file);
        undo.push(e);
        undoBlocks += e.count();
        for (Entry r : redo) r.delete();
        redo.clear();
        redoBlocks = 0;
        while (undoBlocks > MAX_TOTAL_BLOCKS && undo.size() > 1) {
            Entry old = undo.pollLast();
            undoBlocks -= old.count();
            old.delete();
        }
    }

    /** Pops every entry of the newest transaction (the whole last edit). */
    public synchronized List<Entry> popUndoGroup() {
        if (undo.isEmpty()) return List.of();
        long txn = undo.peek().txn();
        List<Entry> group = new ArrayList<>();
        while (!undo.isEmpty() && undo.peek().txn() == txn) {
            Entry e = undo.poll();
            undoBlocks -= e.count();
            group.add(e);
            redo.push(e);
            redoBlocks += e.count();
        }
        while (redoBlocks > MAX_TOTAL_BLOCKS && redo.size() > 1) {
            Entry old = redo.pollLast();
            redoBlocks -= old.count();
            old.delete();
        }
        return group;
    }

    public synchronized List<Entry> popRedoGroup() {
        if (redo.isEmpty()) return List.of();
        long txn = redo.peek().txn();
        List<Entry> group = new ArrayList<>();
        while (!redo.isEmpty() && redo.peek().txn() == txn) {
            Entry e = redo.poll();
            redoBlocks -= e.count();
            group.add(e);
            undo.push(e);
            undoBlocks += e.count();
        }
        while (undoBlocks > MAX_TOTAL_BLOCKS && undo.size() > 1) {
            Entry old = undo.pollLast();
            undoBlocks -= old.count();
            old.delete();
        }
        return group;
    }

    public synchronized int undoSize() { return undo.size(); }
    public synchronized int redoSize() { return redo.size(); }

    private static final int HAS_TARGET = 1, HAS_PREV = 2, HAS_L1 = 4, HAS_PREV_L1 = 8;

    private static Path write(List<BlockChange> changes) {
        Path dir = directory;
        if (dir == null) throw new IllegalStateException("UndoBuffer.init was not called");
        Path path = dir.resolve(FILE_SEQ.getAndIncrement() + ".undo.gz");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(path), 1 << 16) {{ def.setLevel(Deflater.BEST_SPEED); }}))) {
            for (BlockChange c : changes) {
                out.writeInt(c.pos.x());
                out.writeInt(c.pos.y());
                out.writeInt(c.pos.z());
                int flags = (c.target != null ? HAS_TARGET : 0) | (c.previous != null ? HAS_PREV : 0)
                    | (c.layer1 != null ? HAS_L1 : 0) | (c.prevLayer1 != null ? HAS_PREV_L1 : 0);
                out.writeByte(flags);
                if (c.target != null) out.writeInt(c.target.blockStateHash());
                if (c.previous != null) out.writeInt(c.previous.blockStateHash());
                if (c.layer1 != null) out.writeInt(c.layer1.blockStateHash());
                if (c.prevLayer1 != null) out.writeInt(c.prevLayer1.blockStateHash());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return path;
    }

    private static List<BlockChange> read(Path path, int count) {
        List<BlockChange> out = new ArrayList<>(count);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(path), 1 << 16)))) {
            for (int i = 0; i < count; i++) {
                Vec3 pos = new Vec3(in.readInt(), in.readInt(), in.readInt());
                int flags = in.readUnsignedByte();
                BlockState target = (flags & HAS_TARGET) != 0 ? state(in.readInt()) : null;
                BlockState previous = (flags & HAS_PREV) != 0 ? state(in.readInt()) : null;
                BlockState layer1 = (flags & HAS_L1) != 0 ? state(in.readInt()) : null;
                BlockState prevLayer1 = (flags & HAS_PREV_L1) != 0 ? state(in.readInt()) : null;
                BlockChange c = new BlockChange(pos, target, layer1);
                c.previous = previous;
                c.prevLayer1 = prevLayer1;
                out.add(c);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static BlockState state(int hash) {
        return Registries.BLOCKSTATE.get(hash);
    }
}
