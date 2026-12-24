# Omni Pocket Release R8 / ProGuard Rules

# Preserve readable stack traces.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep all native JNI methods and their declaring classes.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# JNI classes instantiated from C++ via FindClass / GetMethodID("<init>", ...).
-keep class com.tiggy.bako.engine.NativeDecisionResult { *; }
-keep class com.tiggy.bako.engine.NativeLlmResult { *; }
-keep class com.tiggy.bako.engine.GgufBackendCapabilities { *; }

# JNI engine holders & callback interfaces invoked from native C++ via GetMethodID.
-keep class com.tiggy.bako.engine.LocalDecisionEngine { *; }
-keep class com.tiggy.bako.engine.LocalLlamaChatEngine { *; }
-keep class com.tiggy.bako.engine.LocalLlamaEmbeddingEngine { *; }
-keep class com.tiggy.bako.engine.LocalLlmEngine { *; }
-keep class com.tiggy.bako.engine.NativeEngineBridge { *; }

-keep class com.tiggy.bako.engine.NativeLlmStream { *; }
-keep interface com.tiggy.bako.engine.LlmStreamCallback { *; }
-keep class * implements com.tiggy.bako.engine.LlmStreamCallback {
    boolean onToken(java.lang.String);
}

-keep interface com.tiggy.bako.engine.DecisionProgressCallback { *; }
-keep class * implements com.tiggy.bako.engine.DecisionProgressCallback {
    boolean onProgress(int, int);
}

-keep interface com.tiggy.bako.engine.LogByteCallback { *; }
-keep class * implements com.tiggy.bako.engine.LogByteCallback {
    void onBytes(byte[]);
}

-keep interface com.tiggy.bako.engine.TtsStreamCallback { *; }
-keep class * implements com.tiggy.bako.engine.TtsStreamCallback {
    void onPcmChunk(short[], int);
    void onLog(java.lang.String);
}

# Qwen-Image 2.1 native library & JNI progress callback.
-keep class com.scsonic.qwenimage21.** { *; }
-keep class * implements com.scsonic.qwenimage21.QwenImage21$ProgressListener {
    void onProgress(int);
}

# Preserve enum valueOf() / values() used for SharedPreferences & JSON persistence.
-keepclassmembers enum com.tiggy.bako.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ONNX Runtime JNI classes used for offline background removal / matting.
-keep class ai.onnxruntime.** { *; }
