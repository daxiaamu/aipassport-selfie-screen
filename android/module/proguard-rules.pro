# LSPosed creates this entry point by the class name in assets/xposed_init.
-keep class io.aipassport.selfie.PassportXposed {
    public <init>();
    public void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage$LoadPackageParam);
}
