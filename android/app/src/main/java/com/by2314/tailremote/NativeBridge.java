package com.by2314.tailremote;

public class NativeBridge {
    static { System.loadLibrary("tailremote_jni"); }
    public interface Callback {
        void onRequestKeyframe();
        void onInputData(byte[] data);
        void onTargetBitrate(int bitrateBps);
    }
    public static native long nativeCreate(Callback cb);
    public static native void nativeDestroy(long ptr);
    public static native String nativeHandleOffer(long ptr, String sdp, String[] ips);
    public static native void nativeSetPreferredCodec(long ptr, String codec);
    public static native void nativeSetBitrateLimits(long ptr, int minBps, int maxBps);
    public static native int nativeSendVideoFrame(long ptr, byte[] data, int len, boolean key, long ptsNs,
                                                  int codec, byte[] vps, byte[] sps, byte[] pps);
    public static native int nativeGetNegotiatedCodec(long ptr);
    public static native String[] nativeGetStats(long ptr);
}