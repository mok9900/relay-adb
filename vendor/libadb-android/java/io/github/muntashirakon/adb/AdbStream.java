// SPDX-License-Identifier: BSD-3-Clause AND (GPL-3.0-or-later OR Apache-2.0)

package io.github.muntashirakon.adb;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/**
 * A logical ADB stream. One monitor protects data, close and ready transitions.
 * A peer CLOSE terminates writes immediately. Already received WRTE bytes must
 * remain readable, including the partially consumed last packet.
 */
// Copyright 2013 Cameron Gutman
public class AdbStream implements Closeable {
    private final AdbConnection mAdbConnection;
    private final int mLocalId;
    private volatile int mRemoteId;
    private boolean mWriteReady;
    private boolean mPeerClosed;
    private boolean mLocalClosed;
    private final ArrayDeque<ByteBuffer> mReadQueue = new ArrayDeque<>();
    private long mIoTimeoutNanos;

    AdbStream(AdbConnection adbConnection, int localId) {
        mAdbConnection = adbConnection;
        mLocalId = localId;
    }

    public AdbInputStream openInputStream() { return new AdbInputStream(this); }
    public AdbOutputStream openOutputStream() { return new AdbOutputStream(this); }

    /** Zero preserves the interactive terminal's indefinite idle wait. */
    public synchronized void setIoTimeoutMillis(int millis) {
        if (millis < 0) throw new IllegalArgumentException();
        mIoTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(millis);
    }

    synchronized void addPayload(byte[] payload) {
        if (!mLocalClosed && !mPeerClosed && payload != null && payload.length != 0) {
            // Message.parse owns a fresh array for each packet.
            mReadQueue.addLast(ByteBuffer.wrap(payload));
            notifyAll();
        }
    }

    void sendReady() throws IOException {
        mAdbConnection.sendPacket(AdbProtocol.generateReady(mLocalId, mRemoteId));
    }

    void updateRemoteId(int remoteId) { mRemoteId = remoteId; }

    synchronized void readyForWrite() {
        mWriteReady = true;
        notifyAll();
    }

    synchronized void awaitOpen(long timeoutMillis) throws IOException, InterruptedException {
        long start = System.nanoTime();
        long timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!mWriteReady && !mPeerClosed && !mLocalClosed) {
            long remaining = timeout - (System.nanoTime() - start);
            if (remaining <= 0) throw new SocketTimeoutException("ADB stream open timed out");
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        if (!mWriteReady || isClosed()) {
            throw new ConnectException("Stream open actively rejected by remote peer.");
        }
    }

    synchronized void notifyClose(boolean closedByPeer) {
        if (closedByPeer) {
            mPeerClosed = true;
        } else {
            mLocalClosed = true;
            mReadQueue.clear();
        }
        notifyAll();
    }

    private void awaitIo(long start) throws IOException {
        try {
            if (mIoTimeoutNanos == 0) {
                wait();
            } else {
                long remaining = mIoTimeoutNanos - (System.nanoTime() - start);
                if (remaining <= 0) throw new SocketTimeoutException("ADB stream idle timeout");
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw (InterruptedIOException) new InterruptedIOException("ADB wait interrupted").initCause(e);
        }
    }

    private static void bounds(byte[] bytes, int offset, int length) {
        if (offset < 0 || length < 0 || offset > bytes.length - length) {
            throw new IndexOutOfBoundsException();
        }
    }

    public synchronized int read(byte[] bytes, int offset, int length) throws IOException {
        bounds(bytes, offset, length);
        if (length == 0) return 0;
        long start = System.nanoTime();
        while (mReadQueue.isEmpty()) {
            if (mPeerClosed || mLocalClosed) return -1;
            awaitIo(start);
        }
        ByteBuffer head = mReadQueue.getFirst();
        int n = Math.min(length, head.remaining());
        head.get(bytes, offset, n);
        if (!head.hasRemaining()) mReadQueue.removeFirst();
        return n;
    }

    private synchronized void awaitWrite() throws IOException {
        long start = System.nanoTime();
        while (!mWriteReady && !mLocalClosed && !mPeerClosed) awaitIo(start);
        if (mLocalClosed || mPeerClosed) throw new IOException("Stream closed");
        mWriteReady = false;
    }

    public void write(byte[] bytes, int offset, int length) throws IOException {
        bounds(bytes, offset, length);
        if (length == 0) return;
        int maxData;
        try {
            maxData = mAdbConnection.getMaxData();
        } catch (InterruptedException | AdbPairingRequiredException e) {
            throw new IOException(e);
        }
        if (maxData <= 0) throw new IOException("Invalid ADB packet size");
        while (length > 0) {
            awaitWrite();
            int n = Math.min(length, maxData);
            mAdbConnection.sendPacket(AdbProtocol.generateWrite(mLocalId, mRemoteId, bytes, offset, n));
            offset += n;
            length -= n;
        }
    }

    public void flush() throws IOException {
        synchronized (this) {
            if (mLocalClosed) throw new IOException("Stream closed");
            // Each WRTE has already flushed. A short reply can race with this flush.
            if (mPeerClosed) return;
        }
        mAdbConnection.flushPacket();
    }

    @Override
    public void close() throws IOException {
        boolean sendClose;
        synchronized (this) {
            if (mLocalClosed) return;
            sendClose = !mPeerClosed && mRemoteId != 0;
            notifyClose(false);
        }
        mAdbConnection.forgetStream(mLocalId, this);
        if (sendClose) mAdbConnection.sendPacket(AdbProtocol.generateClose(mLocalId, mRemoteId));
    }

    public synchronized boolean isClosed() {
        return mLocalClosed || (mPeerClosed && mReadQueue.isEmpty());
    }

    public synchronized int available() {
        ByteBuffer head = mReadQueue.peekFirst();
        return head == null ? 0 : head.remaining();
    }
}
