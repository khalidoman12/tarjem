package com.khalid.tarjem;

/** Thin bridge to whisper.cpp running on the phone itself. */
public class Whisper {
    static { System.loadLibrary("tarjemwhisper"); }

    static native long init(String modelPath);
    static native void free(long ctx);
    static native String transcribe(long ctx, float[] samples, int threads, String language, String prompt);
}
