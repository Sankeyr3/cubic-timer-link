package com.hatopigeon.cubictimer.link;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A pair of streams between two devices that survive the loss of the connection. Everything is kept
 * until the other device confirms it, and after every reconnection both tell each other how much
 * they have received, so the rest is sent again.
 */
class ReliablePipe {
    interface Transport {
        /** Sends a frame to the other device. It may be lost if there is no connection. */
        void send(byte[] frame);
    }

    private static final byte DATA = 1; // Number of the frame, content
    private static final byte ACK = 2; // How many frames have been received
    private static final byte RESUME = 3; // The same, but the rest has to be sent again

    private final Transport transport;

    // Everything below is guarded by "this"
    private final ArrayDeque<byte[]> unconfirmed = new ArrayDeque<>();
    private int confirmed;
    private int received;
    // The other device is there and has told what it needs
    private boolean ready;
    private final ArrayDeque<byte[]> incoming = new ArrayDeque<>();
    private int incomingOffset;
    private boolean finished;

    ReliablePipe(Transport transport) {
        this.transport = transport;
    }

    /** There is a (new) connection with the other device. */
    void onLinked() {
        final byte[] resume;
        synchronized (this) {
            ready = false;
            resume = frame(RESUME, received, null);
        }
        transport.send(resume);
    }

    /** @return false if the frame is not valid */
    boolean onFrame(byte[] frame) {
        if (frame.length < 5) return false;
        ByteBuffer buffer = ByteBuffer.wrap(frame);
        byte type = buffer.get();
        int number = buffer.getInt();
        final List<byte[]> toSend = new ArrayList<>();
        synchronized (this) {
            switch (type) {
                case DATA:
                    if (number > received) return true; // It will be sent again
                    if (number == received && !finished) {
                        received++;
                        incoming.add(Arrays.copyOfRange(frame, 5, frame.length));
                        notifyAll();
                    }
                    toSend.add(frame(ACK, received, null));
                    break;
                case ACK:
                case RESUME:
                    if (number > confirmed + unconfirmed.size()) return false;
                    while (confirmed < number) {
                        unconfirmed.remove();
                        confirmed++;
                    }
                    if (type == RESUME) {
                        // The new ones have to wait for these
                        ready = true;
                        int next = confirmed;
                        for (byte[] content : unconfirmed) toSend.add(frame(DATA, next++, content));
                    }
                    break;
                default:
                    return false;
            }
            // Sent here to keep the order. The transport never blocks.
            for (byte[] f : toSend) transport.send(f);
        }
        return true;
    }

    /** There will be no more data. What has already arrived can still be read. */
    synchronized void finish() {
        finished = true;
        notifyAll();
    }

    final OutputStream out = new OutputStream() {
        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len == 0) return;
            synchronized (ReliablePipe.this) {
                if (finished) throw new IOException("Closed");
                byte[] content = Arrays.copyOfRange(b, off, off + len);
                int number = confirmed + unconfirmed.size();
                unconfirmed.add(content);
                if (ready) transport.send(frame(DATA, number, content));
            }
        }
    };

    final InputStream in = new InputStream() {
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            synchronized (ReliablePipe.this) {
                while (incoming.isEmpty()) {
                    if (finished) return -1;
                    try {
                        ReliablePipe.this.wait();
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException();
                    }
                }
                byte[] first = incoming.peek();
                int n = Math.min(len, first.length - incomingOffset);
                System.arraycopy(first, incomingOffset, b, off, n);
                incomingOffset += n;
                if (incomingOffset == first.length) {
                    incoming.remove();
                    incomingOffset = 0;
                }
                return n;
            }
        }
    };

    private static byte[] frame(byte type, int number, byte[] content) {
        ByteBuffer buffer = ByteBuffer.allocate(5 + (content == null ? 0 : content.length));
        buffer.put(type).putInt(number);
        if (content != null) buffer.put(content);
        return buffer.array();
    }
}
