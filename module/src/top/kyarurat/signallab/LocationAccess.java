package top.kyarurat.signallab;

/**
 * Pure location-access checks, kept separate from Android services so they can be
 * regression-tested without a device. The mode values match AppOpsManager's public
 * constants (MODE_ALLOWED, MODE_IGNORED, MODE_ERRORED, MODE_DEFAULT, MODE_FOREGROUND).
 */
final class LocationAccess {
    static final int MODE_ALLOWED=0, MODE_IGNORED=1, MODE_ERRORED=2, MODE_DEFAULT=3, MODE_FOREGROUND=4;

    private LocationAccess() { }

    static boolean allowed(String provider,boolean fineGranted,boolean coarseGranted,
            int fineMode,int coarseMode,boolean foreground,boolean backgroundGranted,int targetSdk) {
        boolean gps="gps".equals(provider);
        if(!gps && !"network".equals(provider) && !"fused".equals(provider))return false;

        boolean fine=fineGranted && modeAllows(fineMode,foreground);
        boolean coarse=coarseGranted && modeAllows(coarseMode,foreground);
        if(gps && !fine)return false;
        if(!gps && !fine && !coarse)return false;

        // Apps targeting Android 10 or newer need a separate background grant.
        // Legacy apps receive background access with their foreground grant.
        if(!foreground && targetSdk>=29 && !backgroundGranted)return false;
        return true;
    }

    private static boolean modeAllows(int mode,boolean foreground) {
        return mode==MODE_ALLOWED || mode==MODE_DEFAULT || (mode==MODE_FOREGROUND && foreground);
    }
}
