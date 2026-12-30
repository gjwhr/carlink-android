package io.github.muntashirakon.crypto.spake2;

import javax.security.auth.Destroyable;

/**
 * ADB 无线调试配对使用的 SPAKE2 上下文（与 libspake2.so 的 JNI 类名/方法签名保持一致）。
 */
public class Spake2Context implements Destroyable {

    private long ctx;
    private boolean destroyed;

    static {
        System.loadLibrary("spake2");
    }

    /**
     * @param role 1 = Alice（客户端/手机），2 = Bob（车机端）
     */
    public Spake2Context(int role, byte[] myName, byte[] theirName) {
        if (role != 1 && role != 2) throw new IllegalArgumentException("role");
        this.ctx = allocNewContext(role - 1, myName, theirName);
        if (this.ctx == 0) throw new UnsupportedOperationException("Could not allocate native context");
    }

    private static native long allocNewContext(int role, byte[] myName, byte[] theirName);
    private static native void destroy(long ctx);
    private static native byte[] generateMessage(long ctx, byte[] password);
    private static native byte[] processMessage(long ctx, byte[] peerMessage);

    public byte[] a(byte[] password) {
        if (destroyed) throw new IllegalStateException("The context was destroyed.");
        byte[] msg = generateMessage(ctx, password);
        if (msg == null) throw new IllegalStateException("Generated empty message");
        return msg;
    }

    public byte[] b(byte[] peerMessage) {
        if (destroyed) throw new IllegalStateException("The context was destroyed.");
        byte[] key = processMessage(ctx, peerMessage);
        if (key == null) throw new IllegalStateException("No key was returned");
        return key;
    }

    @Override
    public void destroy() {
        if (!destroyed) {
            destroyed = true;
            destroy(ctx);
        }
    }

    @Override
    public boolean isDestroyed() {
        return destroyed;
    }
}