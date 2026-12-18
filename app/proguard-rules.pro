# Keep JNI native methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# chiaki JNI 回调接口的实现类与方法不能被 R8 裁剪或改名
-keep interface com.gtaviradio.subtitles.streaming.ChiakiCallbacks { *; }
-keep class * implements com.gtaviradio.subtitles.streaming.ChiakiCallbacks {
    void onEvent(int, java.lang.String);
    void onRegisterResult(int, boolean, java.lang.String, java.lang.String, java.lang.String);
}
