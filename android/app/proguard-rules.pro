-keep class com.by2314.tailremote.NativeBridge { *; }
-keepclassmembers class * implements com.by2314.tailremote.NativeBridge$Callback {
    public void onRequestKeyframe();
    public void onInputData(byte[]);
    public void onTargetBitrate(int);
}
-keep class com.by2314.tailremote.HostService { *; }
-keep class com.by2314.tailremote.TouchService { *; }
-keep class com.by2314.tailremote.MainActivity { *; }