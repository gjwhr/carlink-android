package dalvik.system;

/** 仅用于编译 HiddenApiBypass 的占位类；运行时使用系统真实的 dalvik.system.VMRuntime，不会打进 APK */
public class VMRuntime {
    public static VMRuntime getRuntime() { return null; }
    public void setHiddenApiExemptions(String[] signaturePrefixes) {}
}