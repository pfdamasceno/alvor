-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class com.alvor.morning.bridge.AlvorJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.alvor.morning.model.** { *; }
