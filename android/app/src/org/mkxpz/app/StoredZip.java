package org.mkxpz.app;

import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

/**
 * Reads a zip file whose entries are all stored without compression, and which may itself be a part
 * of a larger file (the asset game.zip inside the APK). java.util.zip can only read such an archive
 * as a stream, one entry after the other; here several threads extract it at once.
 */
final class StoredZip {
    private static final int END_SIGNATURE = 0x06054b50;
    private static final int END_SIZE = 22;
    private static final int CENTRAL_SIGNATURE = 0x02014b50;
    private static final int CENTRAL_SIZE = 46;
    private static final int LOCAL_SIGNATURE = 0x04034b50;
    private static final int LOCAL_SIZE = 30;
    private static final int BUFFER_SIZE = 1 << 20;

    /** What creating a file costs, in bytes written: it keeps the progress even over many small files. */
    private static final long FILE_COST = 16384;

    private static final class Entry {
        String name;
        long size;
        long crc;
        long header;
    }

    private final FileChannel channel;
    private final long start;
    private final List<Entry> entries = new ArrayList<Entry>();
    private long contentSize;

    StoredZip(FileChannel channel, long start, long length) throws IOException {
        this.channel = channel;
        this.start = start;

        int tailSize = (int) Math.min(length, END_SIZE + 0xffff);
        ByteBuffer tail = read(length - tailSize, tailSize);
        int end = tailSize - END_SIZE;
        while (end >= 0 && tail.getInt(end) != END_SIGNATURE) {
            end--;
        }
        if (end < 0) {
            throw new IOException("Not a zip file");
        }
        int count = u16(tail, end + 10);
        long directorySize = u32(tail, end + 12);
        long directoryOffset = u32(tail, end + 16);
        if (count == 0xffff || directorySize > Integer.MAX_VALUE || directoryOffset + directorySize > length) {
            throw new IOException("Unsupported or damaged zip file");
        }

        ByteBuffer directory = read(directoryOffset, (int) directorySize);
        int at = 0;
        for (int i = 0; i < count; i++) {
            if (at + CENTRAL_SIZE > directorySize || directory.getInt(at) != CENTRAL_SIGNATURE) {
                throw new IOException("Damaged zip directory");
            }
            Entry entry = new Entry();
            entry.crc = u32(directory, at + 16);
            entry.size = u32(directory, at + 24);
            entry.header = u32(directory, at + 42);
            int nameSize = u16(directory, at + 28);
            int next = at + CENTRAL_SIZE + nameSize + u16(directory, at + 30) + u16(directory, at + 32);
            if (next > directorySize) {
                throw new IOException("Damaged zip directory");
            }
            entry.name = new String(directory.array(), at + CENTRAL_SIZE, nameSize, StandardCharsets.UTF_8);
            if (u16(directory, at + 10) != 0 || u32(directory, at + 20) != entry.size) {
                throw new IOException("Compressed zip entry: " + entry.name);
            }
            contentSize += entry.size;
            entries.add(entry);
            at = next;
        }
    }

    List<String> names() {
        List<String> names = new ArrayList<String>();
        for (Entry entry : entries) {
            names.add(entry.name);
        }
        return names;
    }

    /** The content of a short text file, or null when there is none of this name. */
    String readText(String name) throws IOException {
        for (Entry entry : entries) {
            if (entry.name.equals(name) && entry.size < BUFFER_SIZE) {
                ByteBuffer header = read(entry.header, LOCAL_SIZE);
                ByteBuffer text = read(entry.header + LOCAL_SIZE + u16(header, 26) + u16(header, 28), (int) entry.size);
                return new String(text.array(), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /** Size of all the files once extracted. */
    long contentSize() {
        return contentSize;
    }

    int entryCount() {
        return entries.size();
    }

    /** The value that the progress counter of extract() reaches at the end. */
    long totalWork() {
        return contentSize + FILE_COST * entries.size();
    }

    /** Extracts everything into an existing, empty folder. */
    void extract(final File target, int threadCount, final AtomicLong progress) throws IOException {
        final List<Entry> files = new ArrayList<Entry>();
        String root = target.getCanonicalPath();
        Set<String> folders = new HashSet<String>();
        for (Entry entry : entries) {
            File file = new File(target, entry.name);
            boolean isFolder = entry.name.endsWith("/");
            File folder = isFolder ? file : file.getParentFile();
            if (folders.add(folder.getPath())) {
                // The target holds no link, so a file is inside it as soon as its folder is
                String path = folder.getCanonicalPath();
                if (!path.equals(root) && !path.startsWith(root + File.separator)) {
                    throw new IOException("Zip entry outside of the target folder: " + entry.name);
                }
                if (!folder.isDirectory() && !folder.mkdirs()) {
                    throw new IOException("Cannot create the folder " + folder);
                }
            }
            if (isFolder) {
                progress.addAndGet(FILE_COST);
            } else if (file.getName().equals("..") || file.getName().equals(".")) {
                throw new IOException("Zip entry outside of the target folder: " + entry.name);
            } else {
                files.add(entry);
            }
        }

        final AtomicInteger next = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Runnable worker = new Runnable() {
            @Override
            public void run() {
                try {
                    ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
                    int i;
                    while (failure.get() == null && (i = next.getAndIncrement()) < files.size()) {
                        Entry entry = files.get(i);
                        extract(entry, new File(target, entry.name), buffer, progress);
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            }
        };
        List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < threadCount; i++) {
            Thread thread = new Thread(worker, "extract-" + i);
            thread.start();
            threads.add(thread);
        }
        for (Thread thread : threads) {
            boolean joined = false;
            while (!joined) {
                try {
                    thread.join();
                    joined = true;
                } catch (InterruptedException e) {
                    failure.compareAndSet(null, e);
                }
            }
        }
        Throwable error = failure.get();
        if (error instanceof IOException) {
            throw (IOException) error;
        } else if (error != null) {
            throw new IOException(error.toString(), error);
        }
    }

    /** Reads everything and writes nothing. Throws when an entry is damaged. The work is that of an extraction. */
    void check(AtomicLong progress) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (Entry entry : entries) {
            if (entry.name.endsWith("/")) {
                progress.addAndGet(FILE_COST);
            } else {
                extract(entry, null, buffer, progress);
            }
        }
    }

    /** Extracts one file, or only checks it when there is no file to write. */
    private void extract(Entry entry, File file, ByteBuffer buffer, AtomicLong progress) throws IOException {
        fill(buffer, entry.header, LOCAL_SIZE);
        if (buffer.getInt(0) != LOCAL_SIGNATURE) {
            throw new IOException("Damaged zip entry: " + entry.name);
        }
        long position = entry.header + LOCAL_SIZE + u16(buffer, 26) + u16(buffer, 28);
        long left = entry.size;
        CRC32 crc = new CRC32();
        FileOutputStream stream = file == null ? null : new FileOutputStream(file);
        try {
            FileChannel out = stream == null ? null : stream.getChannel();
            while (left > 0) {
                int size = (int) Math.min(left, BUFFER_SIZE);
                fill(buffer, position, size);
                crc.update(buffer);
                ((Buffer) buffer).rewind();
                while (out != null && buffer.hasRemaining()) {
                    out.write(buffer);
                }
                position += size;
                left -= size;
                progress.addAndGet(size);
            }
        } finally {
            if (stream != null) {
                stream.close();
            }
        }
        if (crc.getValue() != entry.crc) {
            throw new IOException("Damaged zip entry: " + entry.name);
        }
        progress.addAndGet(FILE_COST);
    }

    private ByteBuffer read(long position, int size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        fill(buffer, position, size);
        return buffer;
    }

    /** Fills the buffer with bytes [position, position + size) of the archive. Does not move the channel. */
    private void fill(ByteBuffer buffer, long position, int size) throws IOException {
        // Buffer's methods, and not the ones that ByteBuffer redefines, which old Android versions do not have
        ((Buffer) buffer).clear();
        ((Buffer) buffer).limit(size);
        long at = start + position;
        while (buffer.hasRemaining()) {
            int count = channel.read(buffer, at);
            if (count < 0) {
                throw new EOFException("Truncated zip file");
            }
            at += count;
        }
        ((Buffer) buffer).flip();
    }

    private static int u16(ByteBuffer buffer, int at) {
        return buffer.getShort(at) & 0xffff;
    }

    private static long u32(ByteBuffer buffer, int at) {
        return buffer.getInt(at) & 0xffffffffL;
    }
}
